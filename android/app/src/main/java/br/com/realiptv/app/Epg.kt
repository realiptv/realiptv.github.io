package br.com.realiptv.app

import android.content.Context
import android.util.Xml
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.File
import java.net.HttpURLConnection
import java.text.Normalizer
import java.util.zip.GZIPInputStream

/**
 * Guia de programação (XMLTV).
 * Fica guardado aqui no Android (memória + arquivo compacto) e a tela pede só os canais que está mostrando —
 * assim aparelhos fracos (Fire Stick, TV Box) não travam processando o guia inteiro.
 */
object Epg {
    private class Prog(val start: Long, val stop: Long, val title: String, val desc: String)

    @Volatile private var data: HashMap<String, ArrayList<Prog>> = HashMap()
    @Volatile private var byName: HashMap<String, String> = HashMap()
    @Volatile private var url = ""
    @Volatile private var at = 0L
    @Volatile private var loadedFromDisk = false

    private val tokens = Regex("\\b(fhd|uhd|hd|sd|4k|h265|hevc|\\[.*?\\]|\\(.*?\\))\\b")
    private val marks = Regex("[\\u0300-\\u036f]")
    private val nonAlnum = Regex("[^a-z0-9]+")

    fun norm(s: String): String {
        val n = Normalizer.normalize(s, Normalizer.Form.NFD).replace(marks, "").lowercase()
        return n.replace(tokens, "").replace(nonAlnum, "")
    }

    fun time(s: String?): Long {
        if (s == null) return 0
        val m = Regex("^(\\d{4})(\\d\\d)(\\d\\d)(\\d\\d)(\\d\\d)(\\d\\d)?\\s*([+-]\\d{4})?").find(s.trim()) ?: return 0
        val g = m.groupValues
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        cal.clear()
        cal.set(g[1].toInt(), g[2].toInt() - 1, g[3].toInt(), g[4].toInt(), g[5].toInt(), if (g[6].isEmpty()) 0 else g[6].toInt())
        var t = cal.timeInMillis
        if (g[7].isNotEmpty()) {
            val sg = if (g[7][0] == '-') -1 else 1
            t -= sg * ((g[7].substring(1, 3).toInt()) * 60 + g[7].substring(3, 5).toInt()) * 60000L
        }
        return t
    }

    private fun esc(s: String) = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ')

    // arquivo compacto: "N\tnome\tid" e "P\tid\tinicio\tfim\ttitulo\tdescricao"
    private fun saveCache(file: File) {
        try {
            file.bufferedWriter().use { w ->
                w.write("U\t$url\t$at\n")
                for ((k, v) in byName) w.write("N\t$k\t$v\n")
                for ((k, list) in data) for (p in list) w.write("P\t$k\t${p.start}\t${p.stop}\t${esc(p.title)}\t${esc(p.desc)}\n")
            }
        } catch (_: Exception) {}
    }

    private fun loadCache(file: File) {
        if (!file.exists()) return
        try {
            val d = HashMap<String, ArrayList<Prog>>(); val n = HashMap<String, String>()
            var u = ""; var a = 0L
            file.bufferedReader().useLines { lines ->
                for (line in lines) {
                    val f = line.split('\t')
                    when (f[0]) {
                        "U" -> if (f.size >= 3) { u = f[1]; a = f[2].toLongOrNull() ?: 0 }
                        "N" -> if (f.size >= 3) n[f[1]] = f[2]
                        "P" -> if (f.size >= 6) d.getOrPut(f[1]) { ArrayList() }.add(Prog(f[2].toLong(), f[3].toLong(), f[4], f[5]))
                    }
                }
            }
            data = d; byName = n; url = u; at = a
        } catch (_: Exception) {}
    }

    /** Baixa/atualiza o guia. Responde só um resumo pequeno (não o guia inteiro). */
    @Synchronized
    fun load(ctx: Context, link: String, force: Boolean, want: JSONObject, open: (String) -> HttpURLConnection): String {
        val file = File(ctx.filesDir, "guia.tsv")
        try { File(ctx.filesDir, "guia.json").delete() } catch (_: Exception) {}   // formato antigo (pesado)
        try {
            if (link.isEmpty()) return JSONObject().put("ok", false).put("error", "sem endereço").toString()
            if (!loadedFromDisk) { loadedFromDisk = true; loadCache(file) }
            if (!force && url == link && System.currentTimeMillis() - at < 8 * 3600_000L && data.isNotEmpty()) {
                return JSONObject().put("ok", true).put("cached", true).put("count", data.size).toString()
            }
            val ids = HashSet<String>(); val names = HashSet<String>()
            want.optJSONArray("ids")?.let { for (i in 0 until it.length()) it.optString(i).lowercase().takeIf { s -> s.isNotEmpty() }?.let(ids::add) }
            want.optJSONArray("names")?.let { for (i in 0 until it.length()) norm(it.optString(i)).takeIf { s -> s.isNotEmpty() }?.let(names::add) }
            val keep = HashSet(ids)
            val nByName = HashMap<String, String>()
            val nData = HashMap<String, ArrayList<Prog>>()
            val from = System.currentTimeMillis() - 3 * 3600_000L
            val to = System.currentTimeMillis() + 30 * 3600_000L

            val c = open(link)
            if (c.responseCode != 200) return JSONObject().put("ok", false).put("error", "O servidor do guia respondeu ${c.responseCode}").toString()
            val ins = BufferedInputStream(c.inputStream, 64 * 1024)
            ins.mark(4); val b0 = ins.read(); val b1 = ins.read(); ins.reset()
            val stream = if (b0 == 0x1f && b1 == 0x8b) BufferedInputStream(GZIPInputStream(ins, 64 * 1024), 64 * 1024) else ins
            stream.use { st ->
                val p = Xml.newPullParser()
                p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                try { p.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true) } catch (_: Exception) {}
                p.setInput(st, null)
                var ev = try { p.eventType } catch (e: Exception) { XmlPullParser.END_DOCUMENT }
                var inProg = false; var inChan = false; var skip = false
                var chId = ""; var pCh = ""; var pSt = 0L; var pSp = 0L; var title = ""; var desc = ""
                var field = ""
                val sb = StringBuilder()
                while (ev != XmlPullParser.END_DOCUMENT) {
                    when (ev) {
                        XmlPullParser.START_TAG -> when (p.name) {
                            "channel" -> { inChan = true; chId = p.getAttributeValue(null, "id") ?: "" }
                            "programme" -> {
                                inProg = true; title = ""; desc = ""
                                pCh = (p.getAttributeValue(null, "channel") ?: "").lowercase()
                                pSt = time(p.getAttributeValue(null, "start")); pSp = time(p.getAttributeValue(null, "stop"))
                                // programa de canal que não está na lista ou fora do horário: nem lê o texto
                                skip = !keep.contains(pCh) || pSt == 0L || (if (pSp > 0) pSp else pSt + 3600_000L) < from || pSt > to
                            }
                            "display-name" -> { field = p.name; sb.setLength(0) }
                            "title", "desc" -> { if (!skip) { field = p.name; sb.setLength(0) } }
                        }
                        XmlPullParser.TEXT -> if (field.isNotEmpty()) sb.append(p.text)
                        XmlPullParser.END_TAG -> when (p.name) {
                            "display-name" -> {
                                if (inChan) { val k = norm(sb.toString()); if (k.isNotEmpty() && names.contains(k) && !nByName.containsKey(k)) { nByName[k] = chId; keep.add(chId.lowercase()) } }
                                field = ""
                            }
                            "title" -> { if (inProg && !skip && title.isEmpty()) title = sb.toString().trim(); field = "" }
                            "desc" -> { if (inProg && !skip && desc.isEmpty()) desc = sb.toString().trim().take(300); field = "" }
                            "channel" -> inChan = false
                            "programme" -> {
                                inProg = false
                                if (!skip) nData.getOrPut(pCh) { ArrayList() }.add(Prog(pSt, if (pSp > 0) pSp else pSt + 3600_000L, title, desc))
                                skip = false
                            }
                        }
                    }
                    ev = try { p.next() } catch (e: Exception) { XmlPullParser.END_DOCUMENT }   // arquivo com defeito: usa o que já leu
                }
            }
            for (l in nData.values) l.sortBy { it.start }
            data = nData; byName = nByName; url = link; at = System.currentTimeMillis()
            saveCache(file)
            return JSONObject().put("ok", true).put("count", nData.size).toString()
        } catch (e: Throwable) {
            return JSONObject().put("ok", false).put("error", e.message ?: "erro").toString()
        }
    }

    /** Programação de UM canal (pequena): de meia hora atrás até as próximas horas. */
    fun forChannel(tid: String, name: String, hours: Int): String {
        val t = tid.lowercase()
        val key = if (t.isNotEmpty() && data.containsKey(t)) t else (byName[norm(name)] ?: "").lowercase()
        val list = data[key] ?: return "[]"
        val now = System.currentTimeMillis()
        val until = now + hours * 3600_000L
        val out = JSONArray()
        for (p in list) {
            if (p.stop <= now - 1800_000L) continue
            if (p.start > until) break
            out.put(JSONArray().put(p.start).put(p.stop).put(p.title).put(p.desc))
        }
        return out.toString()
    }
}

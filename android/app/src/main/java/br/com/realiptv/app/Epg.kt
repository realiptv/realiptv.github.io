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

/** Guia de programação (XMLTV): lê em partes e guarda só os canais da lista, de agora até ~1 dia e meio. */
object Epg {
    @Volatile private var mem: JSONObject? = null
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

    @Synchronized
    fun load(ctx: Context, url: String, force: Boolean, want: JSONObject, open: (String) -> HttpURLConnection): String {
        val file = File(ctx.filesDir, "guia.json")
        try {
            if (url.isEmpty()) return JSONObject().put("ok", false).put("error", "sem endereço").toString()
            if (!force) {
                if (mem == null && file.exists()) mem = try { JSONObject(file.readText()) } catch (e: Exception) { null }
                val m = mem
                if (m != null && m.optString("url") == url && System.currentTimeMillis() - m.optLong("at") < 8 * 3600_000L) {
                    return JSONObject(m.toString()).put("ok", true).put("cached", true).toString()
                }
            }
            val ids = HashSet<String>(); val names = HashSet<String>()
            want.optJSONArray("ids")?.let { for (i in 0 until it.length()) it.optString(i).lowercase().takeIf { s -> s.isNotEmpty() }?.let(ids::add) }
            want.optJSONArray("names")?.let { for (i in 0 until it.length()) norm(it.optString(i)).takeIf { s -> s.isNotEmpty() }?.let(names::add) }
            val keep = HashSet(ids)
            val byName = JSONObject()
            val data = HashMap<String, JSONArray>()
            var total = 0
            val from = System.currentTimeMillis() - 3 * 3600_000L
            val to = System.currentTimeMillis() + 36 * 3600_000L

            val c = open(url)
            if (c.responseCode != 200) return JSONObject().put("ok", false).put("error", "O servidor do guia respondeu ${c.responseCode}").toString()
            var ins = BufferedInputStream(c.inputStream, 64 * 1024)
            ins.mark(4); val b0 = ins.read(); val b1 = ins.read(); ins.reset()
            val stream = if (b0 == 0x1f && b1 == 0x8b) BufferedInputStream(GZIPInputStream(ins, 64 * 1024), 64 * 1024) else ins
            stream.use { st ->
                val p = Xml.newPullParser()
                p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                try { p.setFeature("http://xmlpull.org/v1/doc/features.html#relaxed", true) } catch (_: Exception) {}
                p.setInput(st, null)
                var ev = try { p.eventType } catch (e: Exception) { XmlPullParser.END_DOCUMENT }
                var inProg = false; var inChan = false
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
                            }
                            "display-name", "title", "desc" -> { field = p.name; sb.setLength(0) }
                        }
                        XmlPullParser.TEXT -> if (field.isNotEmpty()) sb.append(p.text)
                        XmlPullParser.END_TAG -> when (p.name) {
                            "display-name" -> {
                                if (inChan) { val k = norm(sb.toString()); if (k.isNotEmpty() && names.contains(k) && !byName.has(k)) { byName.put(k, chId); keep.add(chId.lowercase()) } }
                                field = ""
                            }
                            "title" -> { if (inProg && title.isEmpty()) title = sb.toString().trim(); field = "" }
                            "desc" -> { if (inProg && desc.isEmpty()) desc = sb.toString().trim().take(400); field = "" }
                            "channel" -> inChan = false
                            "programme" -> {
                                inProg = false
                                val sp = if (pSp > 0) pSp else pSt + 3600_000L
                                if (pSt > 0 && sp >= from && pSt <= to && keep.contains(pCh)) {
                                    data.getOrPut(pCh) { JSONArray() }.put(JSONArray().put(pSt).put(sp).put(title).put(desc)); total++
                                }
                            }
                        }
                    }
                    ev = try { p.next() } catch (e: Exception) { XmlPullParser.END_DOCUMENT }   // arquivo com defeito: usa o que já leu
                }
            }
            val out = JSONObject()
            for ((k, arr) in data) {
                val list = (0 until arr.length()).map { arr.getJSONArray(it) }.sortedBy { it.getLong(0) }
                out.put(k, JSONArray(list))
            }
            val m = JSONObject().put("url", url).put("at", System.currentTimeMillis()).put("byName", byName).put("data", out).put("total", total)
            mem = m
            try { file.writeText(m.toString()) } catch (_: Exception) {}
            return JSONObject(m.toString()).put("ok", true).toString()
        } catch (e: Throwable) {
            return JSONObject().put("ok", false).put("error", e.message ?: "erro").toString()
        }
    }
}

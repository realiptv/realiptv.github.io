package br.com.realiptv.app

import android.app.Activity
import org.json.JSONObject

/** Versão de download direto (site/Downloader): sem loja, o pagamento é o Pix do Mercado Pago. */
class StoreBilling(@Suppress("UNUSED_PARAMETER") act: Activity, @Suppress("UNUSED_PARAMETER") isTV: Boolean, private val emit: (JSONObject) -> Unit) {
    companion object { const val AVAILABLE = false }
    fun restore() {}
    fun buy() { emit(JSONObject().put("type", "error").put("msg", "loja_indisponivel")) }
    fun consume(@Suppress("UNUSED_PARAMETER") token: String) {}
    fun end() {}
}

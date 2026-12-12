package br.com.realiptv.app

import android.app.Activity
import com.android.billingclient.api.*
import com.android.billingclient.api.BillingClient.BillingResponseCode
import com.android.billingclient.api.BillingClient.ProductType
import org.json.JSONObject

/**
 * Versão da loja (Google Play): cobrança pelo Google Play.
 * No celular/tablet o cliente também pode escolher o Pix (programa de escolha de cobrança).
 * Na TV, só Google Play (regra do Google fora da Europa).
 */
class StoreBilling(private val act: Activity, private val isTV: Boolean, private val emit: (JSONObject) -> Unit) {
    companion object { const val AVAILABLE = true; const val PRODUCT = "anuidade_1ano" }

    private var client: BillingClient? = null

    private fun err(r: BillingResult, msg: String? = null) =
        JSONObject().put("type", "error").put("code", r.responseCode).put("msg", msg ?: (r.debugMessage ?: ""))

    private fun deliver(p: Purchase) {
        when (p.purchaseState) {
            Purchase.PurchaseState.PURCHASED -> emit(JSONObject().put("type", "purchase").put("token", p.purchaseToken)
                .put("product", p.products.firstOrNull() ?: PRODUCT).put("order", p.orderId ?: ""))
            Purchase.PurchaseState.PENDING -> emit(JSONObject().put("type", "pending"))
            else -> {}
        }
    }

    private val purchasesListener = PurchasesUpdatedListener { res, purchases ->
        when (res.responseCode) {
            BillingResponseCode.OK -> purchases?.forEach { deliver(it) }
            BillingResponseCode.USER_CANCELED -> emit(JSONObject().put("type", "cancel"))
            BillingResponseCode.ITEM_ALREADY_OWNED -> restore()
            else -> emit(err(res))
        }
    }

    private fun start(then: () -> Unit) {
        client?.let { if (it.isReady) { then(); return } }
        val b = BillingClient.newBuilder(act).setListener(purchasesListener)
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())
        if (!isTV) b.enableUserChoiceBilling { d ->
            emit(JSONObject().put("type", "alternative").put("ext", d.externalTransactionToken)
                .put("product", d.products.firstOrNull()?.id ?: PRODUCT))
        }
        val c = b.build(); client = c
        c.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(r: BillingResult) {
                if (r.responseCode == BillingResponseCode.OK) then() else { client = null; emit(err(r, "loja_indisponivel")) }
            }
            override fun onBillingServiceDisconnected() { client = null }
        })
    }

    /** Reentrega compras já pagas que ainda não foram liberadas (ex.: o app fechou no meio). */
    fun restore() = start {
        client?.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(ProductType.INAPP).build()) { r, list ->
            if (r.responseCode == BillingResponseCode.OK) list.forEach { deliver(it) }
        }
    }

    fun buy() = start {
        val c = client ?: return@start
        val q = QueryProductDetailsParams.newBuilder().setProductList(listOf(
            QueryProductDetailsParams.Product.newBuilder().setProductId(PRODUCT).setProductType(ProductType.INAPP).build())).build()
        c.queryProductDetailsAsync(q) { r, list ->
            val d = list.firstOrNull()
            if (r.responseCode != BillingResponseCode.OK || d == null) { emit(err(r, "produto_indisponivel")); return@queryProductDetailsAsync }
            act.runOnUiThread {
                val p = BillingFlowParams.newBuilder().setProductDetailsParamsList(listOf(
                    BillingFlowParams.ProductDetailsParams.newBuilder().setProductDetails(d).build())).build()
                val res = c.launchBillingFlow(act, p)
                if (res.responseCode != BillingResponseCode.OK) emit(err(res))
            }
        }
    }

    /** Depois que o servidor liberou o aparelho, "consome" a compra para poder renovar no ano seguinte. */
    fun consume(token: String) = start {
        client?.consumeAsync(ConsumeParams.newBuilder().setPurchaseToken(token).build()) { r, _ ->
            emit(JSONObject().put("type", "consumed").put("ok", r.responseCode == BillingResponseCode.OK))
        }
    }

    fun end() { try { client?.endConnection() } catch (_: Throwable) {}; client = null }
}

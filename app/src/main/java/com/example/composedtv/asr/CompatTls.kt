package com.example.composedtv.asr

import android.content.Context
import android.util.Log
import okhttp3.OkHttpClient
import java.io.ByteArrayInputStream
import java.net.Proxy
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/**
 * 老电视（Android 5.x / 6.0）的 HTTPS 兜底。
 *
 * 背景：极米 H1S 是 Android 5.1（API 22），系统根证书库里没有 2021 年后签发的
 * Let's Encrypt 根（ISRG Root X1 等），握手直接报
 * `Trust anchor for certification path not found`，模型下载必然失败。
 *
 * 做法：把 assets/cacert.pem（Mozilla CA 包）里的根证书装进一个内存 KeyStore，
 * 得到一个「新版根证书」TrustManager，再和系统默认的 TrustManager 组成并联校验：
 * 任一链校验通过即放行。等于给老设备补上新根，而不放宽任何校验（仍然严格验证域名与链）。
 */
internal object CompatTls {

    private const val TAG = "CompatTls"
    private const val ASSET_NAME = "cacert.pem"

    @Volatile
    private var cached: X509TrustManager? = null

    /** 供 OkHttp 使用的 X509TrustManager：系统根 ∪ 内置根 */
    fun trustManager(context: Context): X509TrustManager {
        cached?.let { return it }
        val bundled = runCatching { bundledTrustManager(context) }
            .onFailure { Log.w(TAG, "内置根证书加载失败（只用系统根）：${it.message}") }
            .getOrNull()
        val system = runCatching { systemTrustManager() }
            .onFailure { Log.w(TAG, "系统根证书不可用：${it.message}") }
            .getOrNull()
        val merged = when {
            bundled != null && system != null -> MergedTrustManager(listOf(system, bundled))
            bundled != null -> bundled
            system != null -> system
            else -> throw IllegalStateException("没有可用的证书校验器")
        }
        cached = merged
        return merged
    }

    /** 带内置根证书的 OkHttp 客户端（连接/读超时沿用调用方语义，这里给一套通用值） */
    fun newClient(context: Context, ignoreSystemProxy: Boolean = false): OkHttpClient {
        val tm = trustManager(context)
        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(tm), SecureRandom())
        }
        return OkHttpClient.Builder()
            .sslSocketFactory(sslContext.socketFactory, tm)
            .apply { if (ignoreSystemProxy) proxy(Proxy.NO_PROXY) }
            .connectTimeout(20, TimeUnit.SECONDS)
            // 读超时短一点：断了就靠断点续传接着下，避免 20KB/s 卡在一次慢读里
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    private fun bundledTrustManager(context: Context): X509TrustManager {
        val certs = context.assets.open(ASSET_NAME).use { parsePemCerts(it.readBytes()) }
        require(certs.isNotEmpty()) { "内置 CA 包为空" }
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            certs.forEachIndexed { index, cert -> setCertificateEntry("ca_$index", cert) }
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(ks)
        val tm = tmf.trustManagers.filterIsInstance<X509TrustManager>().firstOrNull()
        requireNotNull(tm) { "内置 CA 未生成 X509TrustManager" }
        Log.d(TAG, "内置根证书 ${certs.size} 张，已就绪")
        return tm
    }

    private fun systemTrustManager(): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }

    /** 按 PEM 分块解析，Android 的 CertificateFactory 不支持整包 PEM 一次读多张 */
    private fun parsePemCerts(bytes: ByteArray): List<X509Certificate> {
        val text = String(bytes, Charsets.US_ASCII)
        val cf = CertificateFactory.getInstance("X.509")
        return Regex("-----BEGIN CERTIFICATE-----[^-]*-----END CERTIFICATE-----")
            .findAll(text)
            .mapNotNull { match ->
                runCatching {
                    cf.generateCertificate(ByteArrayInputStream(match.value.toByteArray())) as X509Certificate
                }.getOrNull()
            }
            .toList()
    }

    /** 并联校验：任一 TrustManager 通过即通过；全部失败则抛出最后一个异常 */
    private class MergedTrustManager(
        private val delegates: List<X509TrustManager>
    ) : X509TrustManager {

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            var last: CertificateException? = null
            for (d in delegates) {
                try {
                    d.checkClientTrusted(chain, authType)
                    return
                } catch (e: CertificateException) {
                    last = e
                }
            }
            throw last ?: CertificateException("客户端证书校验失败")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            var last: CertificateException? = null
            for (d in delegates) {
                try {
                    d.checkServerTrusted(chain, authType)
                    return
                } catch (e: CertificateException) {
                    last = e
                }
            }
            throw last ?: CertificateException("服务端证书校验失败")
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> =
            delegates.flatMap { it.acceptedIssuers.toList() }.toTypedArray()
    }
}

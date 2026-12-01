package fr.dagneaud.telecommande

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.IOException
import java.math.BigInteger
import java.net.InetSocketAddress
import java.net.Socket
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.util.Calendar
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509TrustManager
import javax.security.auth.x500.X500Principal
import org.json.JSONObject

/**
 * Connexion au Player Freebox (Android TV) avec le protocole « Android TV Remote v2 ».
 *
 * - Appairage sur le port 6467 : le Player affiche un code, on lui renvoie une
 *   empreinte calculée à partir du code et des deux certificats.
 * - Télécommande sur le port 6466 : messages RemoteMessage (touches, liens d'applis).
 *
 * Le certificat du téléphone est créé dans l'Android Keystore et ne quitte jamais
 * l'appareil. Le certificat du Player est mémorisé à l'appairage puis vérifié.
 *
 * Le Player n'accepte qu'une télécommande connectée à la fois : la dernière arrivée
 * chasse la précédente. Pour que toute la famille puisse s'en servir, on ne se connecte
 * qu'au moment d'envoyer une touche, et on ne se reconnecte jamais tout seul quand un
 * autre téléphone prend la main (sinon chacun chasserait l'autre en boucle).
 */
class AtvRemote(context: Context) {

    private val prefs = context.getSharedPreferences("telecommande", Context.MODE_PRIVATE)
    private val io = Executors.newSingleThreadScheduledExecutor()

    /**
     * unconfigured, needs_pairing, pairing, connecting, error,
     * ready (appairé, pas de connexion ouverte) ou connected.
     */
    @Volatile var state = when {
        prefs.getString(KEY_HOST, null) == null -> "unconfigured"
        prefs.getString(KEY_SERVER_CERT, null) == null -> "needs_pairing"
        else -> "ready"
    }
        private set
    @Volatile var error = ""
        private set
    @Volatile private var isOn: Boolean? = null
    @Volatile private var active = false

    private var pairSocket: SSLSocket? = null
    @Volatile private var remoteSocket: SSLSocket? = null
    /** Connexion acceptée par le Player (il a envoyé set_active) : on peut y envoyer des touches. */
    @Volatile private var readySocket: SSLSocket? = null
    @Volatile private var connectedAt = 0L

    // Champ de texte actif sur la TV (envoyé par le Player quand un clavier s'ouvre).
    @Volatile private var imeCounter = 0L
    @Volatile private var imeFieldCounter = 0L
    @Volatile private var currentApp: String? = null
    private val sendLock = Any()

    val host: String? get() = prefs.getString(KEY_HOST, null)

    // --- Cycle de vie : ouvrir l'appli ne chasse personne, on libère la place en la quittant ---

    fun resume() {
        active = true
    }

    fun pause() {
        active = false
        closeRemote()
        if (state == "connected" || state == "connecting") state = "ready"
    }

    // --- Commandes appelées par la page ---

    fun status(): JSONObject = JSONObject()
        // Pour la page, « appairé » suffit pour afficher la télécommande.
        .put("state", if (state == "ready") "connected" else state)
        .put("error", error)
        .put("host", host ?: JSONObject.NULL)
        .put("is_on", if (state == "connected") isOn ?: JSONObject.NULL else JSONObject.NULL)
        .put("app", currentApp ?: JSONObject.NULL)
        .put("volume", JSONObject.NULL)

    @Synchronized
    fun setHost(newHost: String) {
        closeRemote()
        prefs.edit().putString(KEY_HOST, newHost).remove(KEY_SERVER_CERT).apply()
        error = ""
        connectRemote()
    }

    @Synchronized
    fun pairStart() {
        val h = host ?: throw IOException("Aucun Player choisi")
        closeRemote()
        pairSocket?.closeQuietly()
        try {
            val s = open(h, PAIRING_PORT, timeoutMs = 10_000)
            pairSocket = s
            writeFrame(s.outputStream, outer().message(10, ProtoWriter()
                .string(1, "atvremote").string(2, CLIENT_NAME)))
            expect(s, 11)
            // Code hexadécimal à 6 caractères, saisi sur le téléphone.
            writeFrame(s.outputStream, outer().message(20, ProtoWriter()
                .message(1, ProtoWriter().int(1, 3).int(2, 6)).int(3, 1)))
            expect(s, 20)
            writeFrame(s.outputStream, outer().message(30, ProtoWriter()
                .message(1, ProtoWriter().int(1, 3).int(2, 6)).int(2, 1)))
            expect(s, 31)
            state = "pairing"
            error = ""
        } catch (e: IOException) {
            pairSocket?.closeQuietly()
            state = "needs_pairing"
            error = "Appairage impossible : ${e.message}"
        }
    }

    @Synchronized
    fun pairFinish(rawCode: String) {
        val code = rawCode.trim().uppercase()
        val s = pairSocket
        if (s == null || s.isClosed) {
            state = "needs_pairing"; error = "Le code a expiré, recommencez."; return
        }
        if (!Regex("[0-9A-F]{6}").matches(code)) {
            error = "Le code fait 6 caractères (chiffres et lettres A à F)."; return
        }
        val client = clientCertificate().publicKey as RSAPublicKey
        val serverCert = s.session.peerCertificates[0] as X509Certificate
        val server = serverCert.publicKey as RSAPublicKey
        val digest = MessageDigest.getInstance("SHA-256").run {
            update(client.modulus.unsigned()); update(client.publicExponent.unsigned())
            update(server.modulus.unsigned()); update(server.publicExponent.unsigned())
            update(hex(code.substring(2)))
            digest()
        }
        // Le premier octet de l'empreinte doit correspondre aux 2 premiers caractères du code.
        if (digest[0] != hex(code.substring(0, 2))[0]) {
            error = "Code incorrect, vérifiez-le sur la TV."; return
        }
        try {
            writeFrame(s.outputStream, outer().message(40, ProtoWriter().bytes(1, digest)))
            expect(s, 41)
        } catch (e: IOException) {
            s.closeQuietly()
            state = "needs_pairing"; error = "Code refusé, recommencez."; return
        }
        s.closeQuietly()
        pairSocket = null
        prefs.edit().putString(KEY_SERVER_CERT, fingerprint(serverCert)).apply()
        error = ""
        connectRemote()
    }

    fun sendKey(keyCode: Int) {
        send(ProtoWriter().message(10, ProtoWriter().int(1, keyCode).int(2, DIRECTION_SHORT)))
    }

    /** Écrit du texte dans le champ de saisie ouvert sur la TV (recherche YouTube, etc.). */
    fun sendText(text: String) {
        require(text.isNotEmpty()) { "Rien à écrire" }
        val s = ensureConnected()
        // Juste après une connexion, le Player annonce le champ actif : on lui laisse un instant.
        val wait = connectedAt + 600 - System.currentTimeMillis()
        if (wait > 0) Thread.sleep(wait)
        send(ProtoWriter().message(21, ProtoWriter()
            .int(1, imeCounter)
            .int(2, imeFieldCounter)
            .message(3, ProtoWriter()
                .int(1, 1)
                .message(2, ProtoWriter().int(1, text.length).int(2, text.length).string(3, text)))), s)
    }

    fun launchApp(link: String) {
        send(ProtoWriter().message(90, ProtoWriter().string(1, link)))
    }

    // --- Connexion de télécommande (port 6466) ---

    @Synchronized
    private fun connectRemote() {
        val h = host ?: return
        if (remoteSocket != null) return
        // Reconnexion à la demande : la télécommande reste affichée pendant ce temps.
        if (state != "ready" && state != "connected") state = "connecting"
        val s = try {
            open(h, REMOTE_PORT, timeoutMs = 0)
        } catch (e: SSLException) {
            // Le Player refuse un téléphone qu'il ne connaît pas : il faut appairer.
            state = "needs_pairing"; return
        } catch (e: IOException) {
            // Déjà appairé : on garde la télécommande à l'écran, l'erreur s'affiche à la touche suivante.
            if (state == "ready" || state == "connected") { state = "ready"; return }
            state = "error"; error = "Player injoignable : ${e.message}"
            scheduleReconnect(); return
        }
        val pinned = prefs.getString(KEY_SERVER_CERT, null)
        val actual = fingerprint(s.session.peerCertificates[0] as X509Certificate)
        if (pinned == null || pinned != actual) {
            // Jamais appairé, ou le Player a changé de certificat (réinitialisation) :
            // on n'envoie rien à un appareil qu'on ne reconnaît pas.
            s.closeQuietly()
            state = "needs_pairing"; return
        }
        remoteSocket = s
        Thread({ readLoop(s) }, "telecommande-lecture").start()
    }

    private fun readLoop(s: SSLSocket) {
        var features = FEATURES
        try {
            // Le Player envoie un ping toutes les ~5 s : sans nouvelles, la connexion est morte.
            s.soTimeout = 20_000
            while (true) {
                val msg = readFrame(s.inputStream)
                when {
                    msg.has(1) -> {
                        val supported = msg.message(1)?.long(1) ?: FEATURES.toLong()
                        features = FEATURES and supported.toInt()
                        send(ProtoWriter().message(1, ProtoWriter()
                            .int(1, features)
                            .message(2, ProtoWriter().int(3, 1).string(4, "1")
                                .string(5, "atvremote").string(6, "1.0.0"))), s)
                    }
                    msg.has(2) -> {
                        send(ProtoWriter().message(2, ProtoWriter().int(1, features)), s)
                        readySocket = s
                        connectedAt = System.currentTimeMillis()
                        state = "connected"; error = ""
                    }
                    msg.has(20) -> {
                        val inject = msg.message(20)
                        val app = inject?.message(1)
                        app?.string(12)?.takeIf { it.isNotEmpty() }?.let { currentApp = it }
                        imeCounter = app?.long(1) ?: 0
                        imeFieldCounter = inject?.message(2)?.long(1) ?: 0
                    }
                    msg.has(22) -> {
                        msg.message(22)?.message(2)?.let { imeFieldCounter = it.long(1) ?: 0 }
                    }
                    msg.has(21) -> {
                        val edit = msg.message(21)
                        if (imeCounter == 0L) imeCounter = edit?.long(1) ?: 0
                        if (imeFieldCounter == 0L) imeFieldCounter = edit?.long(2) ?: 0
                    }
                    msg.has(8) -> {
                        val v = msg.message(8)?.long(1) ?: 0
                        send(ProtoWriter().message(9, ProtoWriter().int(1, v)), s)
                    }
                    msg.has(40) -> {
                        isOn = msg.message(40)?.long(1) == 1L
                        readySocket = s
                        state = "connected"; error = ""
                    }
                }
            }
        } catch (e: IOException) {
            synchronized(this) {
                if (remoteSocket === s) {
                    // Le plus souvent, un autre téléphone vient de prendre la main : on le laisse
                    // faire, et on se reconnectera à la prochaine touche.
                    remoteSocket = null
                    readySocket = null
                    s.closeQuietly()
                    if (state != "needs_pairing") { state = "ready"; error = "" }
                }
            }
        }
    }

    private fun scheduleReconnect() {
        if (active) io.schedule({ if (active) connectRemote() }, 5, TimeUnit.SECONDS)
    }

    @Synchronized
    private fun closeRemote() {
        remoteSocket?.closeQuietly()
        remoteSocket = null
        readySocket = null
    }

    private fun send(message: ProtoWriter, socket: SSLSocket? = null) {
        val s = socket ?: ensureConnected()
        synchronized(sendLock) { writeFrame(s.outputStream, message) }
    }

    /** Ouvre la connexion si besoin et attend que le Player l'accepte (quelques dixièmes de seconde). */
    private fun ensureConnected(): SSLSocket {
        readySocket?.let { if (it === remoteSocket) return it }
        connectRemote()
        val deadline = System.currentTimeMillis() + 4_000
        while (System.currentTimeMillis() < deadline) {
            val s = remoteSocket ?: break
            if (readySocket === s) return s
            Thread.sleep(30)
        }
        throw IOException(when (state) {
            "needs_pairing" -> "Ce téléphone doit être appairé de nouveau."
            else -> "Player injoignable. Est-il allumé et sur le même Wi-Fi ?"
        })
    }

    // --- TLS avec le certificat du téléphone ---

    private fun open(h: String, port: Int, timeoutMs: Int): SSLSocket {
        val s = sslContext().socketFactory.createSocket() as SSLSocket
        try {
            s.connect(InetSocketAddress(h, port), 5_000)
            s.soTimeout = if (timeoutMs > 0) timeoutMs else 10_000
            s.startHandshake()
        } catch (e: IOException) {
            s.closeQuietly(); throw e
        }
        return s
    }

    private fun sslContext(): SSLContext {
        val ks = keyStore()
        val key = ks.getKey(ALIAS, null) as PrivateKey
        val cert = clientCertificate()
        val keyManager = object : X509ExtendedKeyManager() {
            override fun chooseClientAlias(t: Array<out String>?, i: Array<out Principal>?, s: Socket?) = ALIAS
            override fun chooseEngineClientAlias(t: Array<out String>?, i: Array<out Principal>?, e: SSLEngine?) = ALIAS
            override fun getClientAliases(t: String?, i: Array<out Principal>?) = arrayOf(ALIAS)
            override fun getCertificateChain(alias: String?) = arrayOf(cert)
            override fun getPrivateKey(alias: String?) = key
            override fun chooseServerAlias(t: String?, i: Array<out Principal>?, s: Socket?): String? = null
            override fun getServerAliases(t: String?, i: Array<out Principal>?): Array<String>? = null
        }
        // Le Player a un certificat auto-signé : on l'accepte ici, puis on compare son
        // empreinte à celle mémorisée lors de l'appairage (voir connectRemote).
        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        return SSLContext.getInstance("TLS").apply { init(arrayOf(keyManager), arrayOf(trustManager), null) }
    }

    private fun keyStore(): KeyStore {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!ks.containsAlias(ALIAS)) {
            val start = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }.time
            val end = Calendar.getInstance().apply { add(Calendar.YEAR, 30) }.time
            KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").run {
                initialize(
                    KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT)
                        .setKeySize(2048)
                        .setCertificateSubject(X500Principal("CN=atvremote"))
                        .setCertificateSerialNumber(BigInteger.ONE)
                        .setCertificateNotBefore(start)
                        .setCertificateNotAfter(end)
                        .setDigests(
                            KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA1, KeyProperties.DIGEST_SHA256,
                            KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512,
                        )
                        .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1, KeyProperties.ENCRYPTION_PADDING_NONE)
                        .build()
                )
                generateKeyPair()
            }
        }
        return ks
    }

    private fun clientCertificate() = keyStore().getCertificate(ALIAS) as X509Certificate

    private fun outer() = ProtoWriter().int(1, 2).int(2, 200)

    private fun expect(s: SSLSocket, field: Int) {
        val msg = readFrame(s.inputStream)
        val status = msg.long(2) ?: 0
        if (status != 200L) throw IOException("le Player a répondu $status")
        if (!msg.has(field)) throw IOException("réponse inattendue du Player")
    }

    companion object {
        const val PAIRING_PORT = 6467
        const val REMOTE_PORT = 6466
        const val CLIENT_NAME = "Telecommande famille"
        const val DIRECTION_SHORT = 3
        // PING | KEY | IME (clavier) | POWER | VOLUME | APP_LINK
        const val FEATURES = 1 or 2 or 4 or 32 or 64 or 512
        private const val ALIAS = "telecommande"
        private const val KEY_HOST = "host"
        private const val KEY_SERVER_CERT = "server_cert"

        fun fingerprint(cert: X509Certificate): String =
            MessageDigest.getInstance("SHA-256").digest(cert.encoded).joinToString("") { "%02x".format(it) }

        private fun hex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

        /** Octets non signés minimaux, comme int.to_bytes côté Python. */
        private fun BigInteger.unsigned(): ByteArray {
            val b = toByteArray()
            return if (b.size > 1 && b[0] == 0.toByte()) b.copyOfRange(1, b.size) else b
        }

        private fun Socket.closeQuietly() = try { close() } catch (_: IOException) {}
    }
}

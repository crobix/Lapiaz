package app.reliefhiver

import android.Manifest.permission.ACCESS_COARSE_LOCATION
import android.Manifest.permission.ACCESS_FINE_LOCATION
import android.annotation.SuppressLint
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.view.View
import android.webkit.GeolocationPermissions
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.io.ByteArrayInputStream
import java.io.IOException

/**
 * Affiche la carte, livrée dans l'application (dossier assets), dans le moteur web d'Android.
 * Aucun moteur de carte natif libre ne sait encore dessiner le relief en 3D.
 */
class MainActivity : Activity() {
    private lateinit var cadre: FrameLayout
    private var carte: WebView? = null
    private val reglages by lazy { getSharedPreferences("carte", MODE_PRIVATE) }

    /** Position de la carte (« #zoom/lat/lon/cap/inclinaison »), gardée d'une ouverture à l'autre. */
    private var vue = ""
    private var visible = false
    /** Un lien de la carte vient d'ouvrir une autre application : l'utilisateur va revenir. */
    private var lienOuvert = false
    private var dernierArret = -DELAI_ARRETS

    /** Réponse attendue par la carte pendant qu'Android demande l'accès à la position. */
    private var attentePosition: ((Boolean) -> Unit)? = null
    private val boussole = Boussole()
    /** Une feuille (réglages, bulletin…) est ouverte sur la carte : le retour d'Android la ferme au lieu de quitter. */
    private var feuilleOuverte = false
    private val retour by lazy { OnBackInvokedCallback { fermerFeuille() } }
    private val miseAJour by lazy { MiseAJour(this) }

    override fun onCreate(etat: Bundle?) {
        super.onCreate(etat)
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        cadre = FrameLayout(this)
        setContentView(cadre)
        vue = reglages.getString("vue", "").orEmpty()
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        val version = WebView.getCurrentWebViewPackage()?.versionName?.substringBefore('.')?.toIntOrNull()
        if (version != null && version < MOTEUR_MINIMUM) Toast.makeText(this, R.string.moteur_ancien, Toast.LENGTH_LONG).show()
    }

    override fun onStart() {
        super.onStart()
        visible = true
        lienOuvert = false
        if (carte == null) ouvrir()
        miseAJour.ouvrir()
    }

    override fun onStop() {
        visible = false
        // Lien ouvert, écran éteint ou « Position » active : l'utilisateur n'a pas fini, l'application ne doit pas se fermer pour une mise à jour
        miseAJour.quitter(libre = !isChangingConfigurations && !lienOuvert && !boussole.voulue && getSystemService(PowerManager::class.java).isInteractive)
        super.onStop()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ouvrir() {
        val web = WebView(this)
        web.setBackgroundColor(Color.TRANSPARENT)
        web.overScrollMode = View.OVER_SCROLL_NEVER
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setSupportZoom(false)
        }
        web.webViewClient = Client()
        web.webChromeClient = Position()
        boussole.voulue = false
        noterFeuille(false)
        web.addJavascriptInterface(Page(), "Appli")
        cadre.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        carte = web
        web.loadUrl("https://$HOTE/index.html$vue")
    }

    override fun onResume() {
        super.onResume()
        carte?.onResume()
        boussole.regler(true)
    }

    override fun onPause() {
        // Plus de calcul, de dessin ni de GPS quand la carte n'est pas à l'écran. Derrière la question d'Android, elle doit rester éveillée pour recevoir la réponse
        if (attentePosition == null) carte?.onPause()
        boussole.regler(false)
        reglages.edit().putString("vue", vue).apply()
        super.onPause()
    }

    override fun onDestroy() {
        carte?.destroy()
        carte = null
        super.onDestroy()
    }

    private fun fermerFeuille() {
        carte?.evaluateJavascript("fermerFeuille()", null)
    }

    private fun noterFeuille(ouverte: Boolean) {
        if (ouverte == feuilleOuverte) return
        feuilleOuverte = ouverte
        if (Build.VERSION.SDK_INT < 33) return
        if (ouverte) onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT, retour)
        else onBackInvokedDispatcher.unregisterOnBackInvokedCallback(retour)
    }

    /** Android 12 et avant. Ensuite, c'est « retour » qui est prévenu. */
    @Deprecated("Remplacé par OnBackInvokedCallback depuis Android 13")
    @Suppress("DEPRECATION")
    override fun onBackPressed() = if (feuilleOuverte) fermerFeuille() else super.onBackPressed()

    override fun onRequestPermissionsResult(code: Int, permissions: Array<String>, resultats: IntArray) {
        super.onRequestPermissionsResult(code, permissions, resultats)
        attentePosition?.invoke(positionAutorisee())
        attentePosition = null
        if (positionAutorisee()) carte?.evaluateJavascript("dispatchEvent(new Event('positionaccordee'))", null)
    }

    /** Vrai aussi pour une position approximative : la carte affiche alors la précision reçue. */
    private fun positionAutorisee() = checkSelfPermission(ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** La carte demande la position quand on touche « Position » : c'est Android qui pose la question. */
    private inner class Position : WebChromeClient() {
        override fun onGeolocationPermissionsShowPrompt(origine: String, reponse: GeolocationPermissions.Callback) {
            val repondre = { oui: Boolean -> reponse.invoke(origine, oui, false) }
            when {
                Uri.parse(origine).host != HOTE -> repondre(false)
                positionAutorisee() -> repondre(true)
                else -> {
                    attentePosition = repondre
                    requestPermissions(arrayOf(ACCESS_FINE_LOCATION, ACCESS_COARSE_LOCATION), 1)
                }
            }
        }

        override fun onGeolocationPermissionsHidePrompt() {
            attentePosition = null
        }
    }

    /** Ce que la carte (index.html) peut demander à l'application, sous le nom « Appli ». */
    private inner class Page {
        /** Quand « Position » s'allume ou s'éteint. */
        @JavascriptInterface
        fun boussole(oui: Boolean) = runOnUiThread {
            boussole.voulue = oui
            boussole.regler(visible)
        }

        /** Quand une feuille s'ouvre ou se ferme. */
        @JavascriptInterface
        fun feuille(ouverte: Boolean) = runOnUiThread { noterFeuille(ouverte) }
    }

    /** Le moteur web d'Android ne transmet pas la boussole à la page : on la lit ici, seulement quand la carte la demande et qu'elle est à l'écran. */
    private inner class Boussole : SensorEventListener {
        private val capteurs by lazy { getSystemService(SensorManager::class.java) }
        private val axes = FloatArray(9)
        var voulue = false

        fun regler(ecran: Boolean) {
            capteurs.unregisterListener(this)
            if (!voulue || !ecran) return
            val capteur = capteurs.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR) ?: capteurs.getDefaultSensor(Sensor.TYPE_GEOMAGNETIC_ROTATION_VECTOR) ?: return
            capteurs.registerListener(this, capteur, SensorManager.SENSOR_DELAY_UI)
        }

        override fun onSensorChanged(mesure: SensorEvent) {
            SensorManager.getRotationMatrixFromVector(axes, mesure.values.copyOf(4))
            // Android estime l'erreur du cap, en radians (-1 : inconnue). Au-delà de 30° environ, la carte prévient
            val floue = mesure.accuracy <= SensorManager.SENSOR_STATUS_ACCURACY_LOW || (mesure.values.getOrNull(4) ?: -1f) > 0.5f
            carte?.evaluateJavascript("regarder(${axes[0]},${axes[3]},${axes[1]},${axes[4]},$floue)", null)
        }

        override fun onAccuracyChanged(capteur: Sensor, precision: Int) = Unit
    }

    private inner class Client : WebViewClient() {
        override fun shouldInterceptRequest(web: WebView, demande: WebResourceRequest): WebResourceResponse? {
            if (demande.url.host != HOTE) return null
            val nom = demande.url.path.orEmpty().trimStart('/')
            return try {
                WebResourceResponse(TYPES[nom.substringAfterLast('.')] ?: "application/octet-stream", "utf-8", assets.open(nom))
            } catch (e: IOException) {
                WebResourceResponse("text/plain", "utf-8", 404, "Absent", emptyMap(), ByteArrayInputStream(ByteArray(0)))
            }
        }

        /** Les liens vers les sources s'ouvrent dans le navigateur, pas à la place de la carte. */
        override fun shouldOverrideUrlLoading(web: WebView, demande: WebResourceRequest): Boolean {
            if (demande.url.host == HOTE) return false
            if (demande.url.scheme == "https") try {
                startActivity(Intent(Intent.ACTION_VIEW, demande.url))
                lienOuvert = true
            } catch (e: ActivityNotFoundException) { /* pas de navigateur : on reste sur la carte */ }
            return true
        }

        override fun doUpdateVisitedHistory(web: WebView, url: String, recharge: Boolean) {
            Uri.parse(url).encodedFragment?.let { vue = "#$it" }
        }

        /**
         * Le moteur web s'est arrêté, le plus souvent faute de mémoire : on rouvre la carte au même endroit.
         * En arrière-plan, on attend le retour à l'écran. Deux arrêts en une minute : la vue est sans doute en cause, on l'oublie.
         */
        override fun onRenderProcessGone(web: WebView, detail: RenderProcessGoneDetail): Boolean {
            cadre.removeView(web)
            web.destroy()
            if (carte !== web) return true
            carte = null
            if (!visible) return true
            val maintenant = SystemClock.elapsedRealtime()
            val repete = maintenant - dernierArret < DELAI_ARRETS
            dernierArret = maintenant
            Toast.makeText(this@MainActivity, if (repete) R.string.arrets_repetes else R.string.relancee, Toast.LENGTH_LONG).show()
            if (repete) { vue = ""; finish() } else ouvrir()
            return true
        }
    }

    private companion object {
        /** Adresse réservée par Android aux fichiers d'une application : rien ne part sur internet. */
        const val HOTE = "appassets.androidplatform.net"
        /** Première version qui signale à la page la barre d'état et la barre de navigation. */
        const val MOTEUR_MINIMUM = 136
        const val DELAI_ARRETS = 60_000L
        val TYPES = mapOf("html" to "text/html", "js" to "text/javascript", "mjs" to "text/javascript", "css" to "text/css", "woff2" to "font/woff2", "webp" to "image/webp", "txt" to "text/plain")
    }
}

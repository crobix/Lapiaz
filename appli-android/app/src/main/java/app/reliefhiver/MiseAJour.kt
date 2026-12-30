package app.reliefhiver

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageInstaller.SessionParams
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * Met l'application à jour depuis les versions publiées sur GitHub, sans magasin.
 *
 * À l'ouverture, on lit version.json et on télécharge la nouvelle version. Une installation ferme l'application :
 * on attend donc qu'elle soit quittée. À partir d'Android 12, une fois l'autorisation donnée, rien n'est demandé.
 * Android refuse toute version qui n'a pas la même signature que celle installée.
 */
class MiseAJour(private val ecran: Activity) {
    private class Version(val code: Int, val nom: String, val fichier: File)

    private val reglages = ecran.getSharedPreferences("maj", Context.MODE_PRIVATE)
    private var dialogue: AlertDialog? = null

    /** L'application arrive à l'écran. */
    fun ouvrir() {
        if (BuildConfig.VERSIONS.isEmpty()) return
        visible = this
        annulerSilencieuse()
        val connue = reglages.getInt("version", 0)
        if (connue != BuildConfig.VERSION_CODE) {
            reglages.edit().clear().putInt("version", BuildConfig.VERSION_CODE).apply()
            if (connue != 0) dire(ecran.getString(R.string.maj_faite, BuildConfig.VERSION_NAME))
        }
        prete?.let {
            proposer(it)
            if (reglages.getInt("echec", 0) != it.code) return   // elle attend d'être installée : rien d'autre à chercher
        }
        val maintenant = System.currentTimeMillis()
        if (recherche || maintenant - verifiee in 0 until DELAI_VERIFICATION) return
        recherche = true
        thread {
            val trouvee = try {
                Result.success(chercher())
            } catch (e: Exception) {   // pas de réseau, GitHub en panne, fichier incomplet : on réessaie à la prochaine ouverture
                Log.w("MiseAJour", e.toString())
                Result.failure(e)
            }
            ecran.runOnUiThread {
                recherche = false
                trouvee.onSuccess {
                    verifiee = maintenant
                    prete = it
                    if (it != null) visible?.proposer(it)
                }
            }
        }
    }

    /** L'application quitte l'écran. [libre] : l'utilisateur ne s'en sert plus, on peut la fermer pour l'installer. */
    fun quitter(libre: Boolean) {
        if (visible === this) visible = null
        dialogue?.dismiss()
        dialogue = null
        val version = prete ?: return
        // Android redemande un accord si deux installations silencieuses se suivent de moins de 30 s
        val tropTot = derniereSilencieuse != 0L && SystemClock.elapsedRealtime() - derniereSilencieuse < DELAI_SILENCIEUSES
        if (libre && !tropTot && silencieuse(version)) installer(version, enSilence = true)
    }

    /** L'utilisateur est revenu : l'installation lancée à sa sortie fermerait la carte sous ses yeux. Elle repartira à la prochaine sortie. */
    private fun annulerSilencieuse() {
        val session = sessionSilencieuse
        if (session == 0) return
        sessionSilencieuse = 0
        reglages.edit().putInt("session", 0).apply()
        try {
            ecran.packageManager.packageInstaller.abandonSession(session)
        } catch (e: Exception) {   // déjà terminée
            Log.w("MiseAJour", e.toString())
        }
    }

    /** Lit la dernière version publiée et la télécharge si elle est plus récente que celle-ci. */
    private fun chercher(): Version? {
        val infos = JSONObject(ouvrirAdresse("${BuildConfig.VERSIONS}/latest/download/version.json") { it.readBytes().decodeToString() })
        val code = infos.getInt("code")
        val nom = infos.getString("version")
        // Un fichier par version : un téléchargement interrompu n'abîme pas celui qui attend
        val fichier = File(ecran.cacheDir, "mise-a-jour-$code.apk")
        ecran.cacheDir.listFiles { f -> f.name.startsWith("mise-a-jour") && (f != fichier || code <= BuildConfig.VERSION_CODE) }?.forEach { it.delete() }
        if (code <= BuildConfig.VERSION_CODE) return null
        val attendue = infos.getString("sha256")
        if (!fichier.exists() || empreinte(fichier) != attendue) {
            ouvrirAdresse("${BuildConfig.VERSIONS}/download/v$nom/relief-hiver.apk") { recu -> fichier.outputStream().use { recu.copyTo(it) } }
            if (empreinte(fichier) != attendue) {
                fichier.delete()
                throw IOException("téléchargement incomplet")
            }
        }
        return Version(code, nom, fichier)
    }

    private fun <T> ouvrirAdresse(adresse: String, lire: (java.io.InputStream) -> T): T {
        val lien = URL(adresse).openConnection() as HttpURLConnection
        lien.connectTimeout = 15_000
        lien.readTimeout = 30_000
        lien.useCaches = false
        try {
            if (lien.responseCode != 200) throw IOException("réponse ${lien.responseCode} pour $adresse")
            return lien.inputStream.use(lire)
        } finally {
            lien.disconnect()
        }
    }

    private fun empreinte(fichier: File): String {
        val calcul = MessageDigest.getInstance("SHA-256")
        fichier.inputStream().use { flux ->
            val bloc = ByteArray(65_536)
            while (true) {
                val lus = flux.read(bloc)
                if (lus < 0) break
                calcul.update(bloc, 0, lus)
            }
        }
        return calcul.digest().joinToString("") { "%02x".format(it) }
    }

    /** Vrai si Android peut l'installer sans rien demander. « essai » garde la version pour laquelle il a quand même demandé ou refusé. */
    private fun silencieuse(version: Version) =
        Build.VERSION.SDK_INT >= 31 && ecran.packageManager.canRequestPackageInstalls() && reglages.getInt("essai", 0) != version.code

    private fun proposer(version: Version) {
        if (dialogue != null) return
        if (silencieuse(version)) {
            if (reglages.getInt("annoncee", 0) != version.code) dire(ecran.getString(R.string.maj_prete, version.nom))
            reglages.edit().putInt("annoncee", version.code).apply()
            return
        }
        if (System.currentTimeMillis() < reglages.getLong("plusTard", 0)) return
        val echec = reglages.getInt("echec", 0) == version.code
        val aAutoriser = Build.VERSION.SDK_INT >= 31 && !ecran.packageManager.canRequestPackageInstalls()
        val (texte, bouton) = when {
            echec -> R.string.maj_echec to R.string.maj_ouvrir_page
            aAutoriser -> R.string.maj_autoriser to R.string.maj_ouvrir_reglage
            else -> R.string.maj_demander to R.string.maj_installer
        }
        dialogue = AlertDialog.Builder(ecran)
            .setTitle(ecran.getString(R.string.maj_titre, version.nom))
            .setMessage(texte)
            .setPositiveButton(bouton) { _, _ ->
                when {
                    echec -> { reporter(); afficher(Intent(Intent.ACTION_VIEW, Uri.parse("${BuildConfig.VERSIONS}/latest"))) }
                    aAutoriser -> afficher(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ecran.packageName}")))
                    else -> installer(version, enSilence = false)
                }
            }
            .setNegativeButton(R.string.maj_plus_tard) { _, _ -> reporter() }
            .setOnCancelListener { reporter() }
            .setOnDismissListener { dialogue = null }
            .show()
    }

    private fun reporter() = reglages.edit().putLong("plusTard", System.currentTimeMillis() + RAPPEL).apply()

    private fun afficher(demande: Intent) {
        try {
            ecran.startActivity(demande)
        } catch (e: ActivityNotFoundException) {
            Log.w("MiseAJour", e.toString())
        }
    }

    private fun dire(texte: String) = Toast.makeText(ecran, texte, Toast.LENGTH_LONG).show()

    private fun installer(version: Version, enSilence: Boolean) {
        if (copie) return
        copie = true
        if (enSilence) derniereSilencieuse = SystemClock.elapsedRealtime()
        thread {
            val installeur = ecran.packageManager.packageInstaller
            var numero = 0
            try {
                val demande = SessionParams(SessionParams.MODE_FULL_INSTALL)
                demande.setAppPackageName(ecran.packageName)
                demande.setSize(version.fichier.length())
                if (Build.VERSION.SDK_INT >= 31) demande.setRequireUserAction(SessionParams.USER_ACTION_NOT_REQUIRED)
                numero = installeur.createSession(demande)
                // Seules les réponses de cette session comptent : l'abandon des précédentes n'est pas un refus de l'utilisateur
                reglages.edit().putInt("session", numero).apply()
                if (enSilence) sessionSilencieuse = numero
                for (ancienne in installeur.mySessions) if (ancienne.sessionId != numero) installeur.abandonSession(ancienne.sessionId)
                installeur.openSession(numero).use { session ->
                    session.openWrite("relief-hiver.apk", 0, version.fichier.length()).use { sortie ->
                        version.fichier.inputStream().use { it.copyTo(sortie) }
                        session.fsync(sortie)
                    }
                    // Android complète cette réponse : elle doit donc être modifiable
                    val reponse = Intent(ecran, Suite::class.java).putExtra("code", version.code)
                    val drapeaux = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                    if (!enSilence || visible == null) session.commit(PendingIntent.getBroadcast(ecran, 0, reponse, drapeaux).intentSender)
                }
            } catch (e: Exception) {
                Log.w("MiseAJour", e.toString())
                val annulee = enSilence && sessionSilencieuse != numero   // par le retour de l'utilisateur
                if (!annulee) ecran.runOnUiThread {   // presque toujours le manque de place : on revérifiera tout à la prochaine ouverture
                    prete = null
                    verifiee = 0
                    if (!enSilence) visible?.dire(ecran.getString(R.string.maj_place))
                }
            }
            ecran.runOnUiThread { copie = false }
        }
    }

    /** Réponse d'Android après une demande d'installation. En cas de succès, c'est déjà la nouvelle version qui la reçoit. */
    class Suite : BroadcastReceiver() {
        override fun onReceive(contexte: Context, reponse: Intent) {
            val reglages = contexte.getSharedPreferences("maj", Context.MODE_PRIVATE)
            val session = reponse.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, 0)
            if (session != reglages.getInt("session", 0)) return
            if (session == sessionSilencieuse) sessionSilencieuse = 0
            val code = reponse.getIntExtra("code", 0)
            when (val etat = reponse.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_SUCCESS -> return
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    // Android veut l'accord de l'utilisateur : à l'écran, on affiche sa question ; sinon on la posera à la prochaine ouverture
                    reglages.edit().putInt("essai", code).apply()
                    @Suppress("DEPRECATION") val question = reponse.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                    if (question != null) visible?.afficher(question)
                }
                PackageInstaller.STATUS_FAILURE_ABORTED -> reglages.edit().putInt("essai", code).putLong("plusTard", System.currentTimeMillis() + RAPPEL).apply()
                PackageInstaller.STATUS_FAILURE_STORAGE -> visible?.dire(contexte.getString(R.string.maj_place))
                else -> {
                    Log.w("MiseAJour", "refusée ($etat) : ${reponse.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                    reglages.edit().putInt("essai", code).putInt("echec", code).apply()
                }
            }
        }
    }

    /** Commun à toute l'application : Android peut recréer l'écran pendant un téléchargement. */
    private companion object {
        /** Celle qui est à l'écran, s'il y en a une. */
        @Volatile var visible: MiseAJour? = null
        /** Installation lancée à la sortie de l'application et pas encore terminée. */
        @Volatile var sessionSilencieuse = 0
        var derniereSilencieuse = 0L
        var prete: Version? = null
        var recherche = false
        var copie = false
        var verifiee = 0L
        const val DELAI_VERIFICATION = 10 * 60_000L
        const val DELAI_SILENCIEUSES = 35_000L
        const val RAPPEL = 24 * 3_600_000L
    }
}

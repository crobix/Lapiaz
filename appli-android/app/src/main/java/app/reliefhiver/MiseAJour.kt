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
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.style.StyleSpan
import android.util.Log
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * Propose les versions publiées sur GitHub, sans magasin.
 *
 * Au lancement, on lit version.json. S'il y a plus récent, une fenêtre montre les nouveautés, avec « Plus tard » et « Installer ».
 * Rien n'est téléchargé avant « Installer ». L'installation ferme l'application : la fenêtre le dit.
 * Android refuse toute version qui n'a pas la même signature que celle installée.
 */
class MiseAJour(private val ecran: Activity) {
    private class Version(val code: Int, val nom: String, val empreinte: String, val taille: Long, val nouveautes: CharSequence)

    /** Un téléchargement suivi de son installation. [avance] : de 0 à 100, puis [INSTALLATION]. */
    private class Travail(val version: Version) {
        @Volatile var annule = false
        @Volatile var avance = 0
    }

    /** Ce qui a empêché la mise à jour, et ce qu'on propose. */
    private enum class Souci(val texte: Int, val bouton: Int) {
        RESEAU(R.string.maj_reseau, R.string.maj_reessayer),
        PLACE(R.string.maj_place, R.string.maj_reessayer),
        ANNULEE(R.string.maj_annulee, R.string.maj_reessayer),
        REFUS(R.string.maj_echec, R.string.maj_ouvrir_page),
    }

    private val reglages = ecran.getSharedPreferences("maj", Context.MODE_PRIVATE)
    private var dialogue: AlertDialog? = null
    private var proposable = true

    /** L'application arrive à l'écran. [retourDeLien] : on ne coupe pas l'utilisateur qui revient d'un lien ouvert depuis la carte. */
    fun ouvrir(retourDeLien: Boolean) {
        if (BuildConfig.VERSIONS.isEmpty()) return
        visible = this
        proposable = !retourDeLien
        val connue = reglages.getInt("version", 0)
        if (connue != BuildConfig.VERSION_CODE) {
            reglages.edit().clear().putInt("version", BuildConfig.VERSION_CODE).apply()
            if (connue != 0) Toast.makeText(ecran, ecran.getString(R.string.maj_faite, BuildConfig.VERSION_NAME), Toast.LENGTH_LONG).show()
        }
        montrer()
        val maintenant = System.currentTimeMillis()
        if (travail != null || recherche || maintenant - verifiee in 0 until DELAI_VERIFICATION) return
        recherche = true
        val debut = SystemClock.elapsedRealtime()
        thread {
            val trouvee = try {
                Result.success(chercher())
            } catch (e: Exception) {   // pas de réseau, GitHub en panne : on réessaie à la prochaine ouverture
                Log.w("MiseAJour", e.toString())
                Result.failure(e)
            }
            ecran.runOnUiThread {
                recherche = false
                trouvee.onSuccess {
                    verifiee = maintenant
                    disponible = it
                    // Réseau lent : la fenêtre surgirait en pleine utilisation, elle attendra la prochaine ouverture
                    if (SystemClock.elapsedRealtime() - debut < ATTENTE || reglages.contains("aInstaller")) visible?.montrer()
                }
            }
        }
    }

    /** L'application quitte l'écran. Un téléchargement demandé continue. */
    fun quitter() {
        if (visible === this) visible = null
        fermer()
    }

    private fun fermer() {
        dialogue?.dismiss()
        dialogue = null
    }

    /** La situation a changé : la fenêtre aussi. */
    private fun remontrer() {
        fermer()
        montrer()
    }

    /**
     * L'application est au premier plan. Si la question d'Android a été posée et qu'elle n'est plus là, soit l'installation commence,
     * soit elle a été fermée sans réponse (il suffit de toucher à côté jusqu'à Android 13) : on laisse alors le choix.
     */
    fun reprendre() {
        if (question == null || !posee) return
        ecran.window.decorView.postDelayed({
            val version = travail?.version
            if (version != null && question != null && visible === this && dialogue == null && ecran.hasWindowFocus())
                fenetre(version, ecran.getText(R.string.maj_attente), R.string.maj_reprendre, plusTard = ::abandonner) { question?.let(::afficher) }
        }, 1_500)
    }

    private fun abandonner() {
        val session = reglages.getInt("session", 0)
        reglages.edit().putInt("session", 0).commit()   // sa réponse ne compte plus
        travail = null
        question = null
        try {
            ecran.packageManager.packageInstaller.abandonSession(session)
        } catch (e: Exception) {   // déjà terminée
            Log.w("MiseAJour", e.toString())
        }
    }

    /** Affiche la fenêtre qui correspond à la situation, s'il en faut une et qu'aucune n'est ouverte. */
    private fun montrer() {
        if (visible !== this || dialogue != null) return
        question?.let {
            if (!posee) afficher(it)
            posee = true
            return   // la suite : Suite si l'utilisateur répond, reprendre() sinon
        }
        travail?.let { return montrerAvance(it) }
        val version = disponible ?: return
        souci?.let {
            souci = null
            return montrerSouci(version, it)
        }
        if (reglages.getInt("aInstaller", 0) == version.code) {   // retour du réglage d'Android ouvert par « Autoriser »
            val recent = System.currentTimeMillis() - reglages.getLong("demandee", 0) in 0 until DELAI_AUTORISATION
            reglages.edit().remove("aInstaller").remove("demandee").apply()
            if (recent && autorisee()) return installer(version)
        }
        if (proposable && System.currentTimeMillis() >= reglages.getLong("plusTard", 0)) proposer(version)
    }

    private fun proposer(version: Version) {
        val texte = SpannableStringBuilder(version.nouveautes)
        if (texte.isNotEmpty()) texte.append("\n\n")
        if (fichier(version).length() != version.taille) texte.append(ecran.getString(R.string.maj_taille, maxOf(1, Math.round(version.taille / 1e6)))).append(" ")
        texte.append(ecran.getText(R.string.maj_ferme))
        fenetre(version, texte, R.string.maj_installer) { if (autorisee()) installer(version) else demanderAutorisation(version) }
    }

    private fun autorisee() = ecran.packageManager.canRequestPackageInstalls()

    /** Reste dans le cache tant que la version n'est pas installée. */
    private fun fichier(version: Version) = File(ecran.cacheDir, "mise-a-jour-${version.code}.apk")

    private fun demanderAutorisation(version: Version) = fenetre(version, ecran.getText(R.string.maj_autoriser), R.string.maj_ouvrir_reglage) {
        reglages.edit().putInt("aInstaller", version.code).putLong("demandee", System.currentTimeMillis()).commit()   // Android peut arrêter l'application dès que l'autorisation change
        afficher(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ecran.packageName}")))
    }

    private fun montrerSouci(version: Version, souci: Souci) = fenetre(version, ecran.getText(souci.texte), souci.bouton) {
        if (souci == Souci.REFUS) {
            reporter()
            afficher(Intent(Intent.ACTION_VIEW, Uri.parse("${BuildConfig.VERSIONS}/latest")))
        } else installer(version)
    }

    /** Une fenêtre avec « Plus tard » et un autre bouton. Le retour d'Android vaut « Plus tard » ; toucher la carte derrière ne fait rien. */
    private fun fenetre(version: Version, texte: CharSequence, bouton: Int, plusTard: () -> Unit = {}, action: () -> Unit) = garder(
        AlertDialog.Builder(ecran)
            .setTitle(ecran.getString(R.string.maj_titre, version.nom))
            .setMessage(texte)
            .setPositiveButton(bouton) { _, _ ->
                dialogue = null
                action()
            }
            .setNegativeButton(R.string.maj_plus_tard) { _, _ ->
                reporter()
                plusTard()
            }
            .setOnCancelListener {
                reporter()
                plusTard()
            },
    )

    private fun garder(constructeur: AlertDialog.Builder) {
        val nouveau = constructeur.create()
        nouveau.setCanceledOnTouchOutside(false)
        nouveau.setOnDismissListener { if (dialogue === nouveau) dialogue = null }
        dialogue = nouveau
        nouveau.show()
    }

    private fun montrerAvance(travail: Travail) {
        val vue = View.inflate(ecran, R.layout.avance, null)
        val constructeur = AlertDialog.Builder(ecran).setTitle(ecran.getString(R.string.maj_version, travail.version.nom)).setView(vue)
        if (travail.avance < INSTALLATION) constructeur
            .setNegativeButton(R.string.maj_annuler) { _, _ -> annuler(travail) }
            .setOnCancelListener { annuler(travail) }
        garder(constructeur)
        peindre(travail)
    }

    /** Met à jour la fenêtre d'avancement. */
    private fun peindre(travail: Travail) {
        val barre = dialogue?.findViewById<ProgressBar>(R.id.barre) ?: return
        val installe = travail.avance == INSTALLATION
        barre.isIndeterminate = installe
        barre.progress = travail.avance
        dialogue?.findViewById<TextView>(R.id.etape)?.text =
            if (installe) ecran.getText(R.string.maj_installation) else ecran.getString(R.string.maj_telechargement, travail.avance)
    }

    private fun annuler(abandonne: Travail) {
        if (abandonne.avance == INSTALLATION) return   // trop tard : Android a déjà le fichier
        abandonne.annule = true
        if (travail === abandonne) travail = null
    }

    private fun installer(version: Version) {
        if (travail != null) return
        val nouveau = Travail(version)
        travail = nouveau
        montrer()
        thread {
            var etape = Souci.RESEAU
            try {
                val fichier = fichier(version)
                // Le fichier, sa copie pour Android, puis l'application installée
                if (ecran.cacheDir.usableSpace < 3 * version.taille) throw IOException("place insuffisante").also { etape = Souci.PLACE }
                if (!fichier.exists() || empreinte(fichier) != version.empreinte) telecharger(nouveau, fichier)
                etape = Souci.PLACE
                ecran.runOnUiThread {
                    if (travail !== nouveau) return@runOnUiThread
                    nouveau.avance = INSTALLATION   // trop tard pour annuler
                    visible?.remontrer()
                }
                if (!nouveau.annule) confier(nouveau, fichier)
            } catch (e: Exception) {
                Log.w("MiseAJour", e.toString())
                ecran.runOnUiThread { terminer(nouveau, etape) }
            }
        }
    }

    private fun telecharger(travail: Travail, fichier: File) {
        // Un fichier à part : un téléchargement interrompu ou annulé n'abîme rien
        val partiel = File.createTempFile("mise-a-jour", ".part", ecran.cacheDir)
        try {
            ouvrirAdresse("${BuildConfig.VERSIONS}/download/v${travail.version.nom}/relief-hiver.apk") { recu ->
                partiel.outputStream().use { sortie ->
                    val bloc = ByteArray(65_536)
                    var total = 0L
                    while (true) {
                        val lus = recu.read(bloc)
                        if (lus < 0) break
                        if (travail.annule) throw IOException("annulé")
                        sortie.write(bloc, 0, lus)
                        total += lus
                        val avance = (100 * total / travail.version.taille).toInt().coerceIn(0, 100)
                        if (avance != travail.avance) {
                            travail.avance = avance
                            ecran.runOnUiThread { if (Companion.travail === travail) visible?.peindre(travail) }
                        }
                    }
                }
            }
            if (empreinte(partiel) != travail.version.empreinte) throw IOException("téléchargement incomplet")
            if (!partiel.renameTo(fichier)) throw IOException("fichier impossible à renommer")
        } finally {
            partiel.delete()
        }
    }

    /** Remet le fichier à Android, qui l'installe. La suite arrive dans [Suite]. */
    private fun confier(travail: Travail, fichier: File) {
        val installeur = ecran.packageManager.packageInstaller
        val demande = SessionParams(SessionParams.MODE_FULL_INSTALL)
        demande.setAppPackageName(ecran.packageName)
        demande.setSize(fichier.length())
        // L'utilisateur vient de toucher « Installer » : Android n'a pas à le redemander
        if (Build.VERSION.SDK_INT >= 31) demande.setRequireUserAction(SessionParams.USER_ACTION_NOT_REQUIRED)
        val numero = installeur.createSession(demande)
        // Seules les réponses de cette session comptent : l'abandon des précédentes n'est pas un refus de l'utilisateur
        reglages.edit().putInt("session", numero).commit()
        for (ancienne in installeur.mySessions) if (ancienne.sessionId != numero) installeur.abandonSession(ancienne.sessionId)
        installeur.openSession(numero).use { session ->
            session.openWrite("relief-hiver.apk", 0, fichier.length()).use { sortie ->
                fichier.inputStream().use { it.copyTo(sortie) }
                session.fsync(sortie)
            }
            // Android complète cette réponse : elle doit donc être modifiable
            val drapeaux = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            if (travail.annule) session.abandon()
            else session.commit(PendingIntent.getBroadcast(ecran, 0, Intent(ecran, Suite::class.java), drapeaux).intentSender)
        }
    }

    /** Lit la dernière version publiée. Rend null si celle-ci est à jour. */
    private fun chercher(): Version? {
        val infos = JSONObject(ouvrirAdresse("${BuildConfig.VERSIONS}/latest/download/version.json") { it.readBytes().decodeToString() })
        val code = infos.getInt("code")
        if (travail == null) ecran.cacheDir.listFiles { f -> f.name.startsWith("mise-a-jour") && (f.name != "mise-a-jour-$code.apk" || code <= BuildConfig.VERSION_CODE) }?.forEach { it.delete() }
        if (code <= BuildConfig.VERSION_CODE) return null
        return Version(code, infos.getString("version"), infos.getString("sha256"), infos.optLong("taille", TAILLE_HABITUELLE), nouveautes(infos))
    }

    /** Ce qui a changé depuis la version installée. Si l'utilisateur en a sauté, chacune a son titre. */
    private fun nouveautes(infos: JSONObject): CharSequence {
        val liste = infos.optJSONArray("nouveautes") ?: return ""
        val versions = (0 until liste.length()).map { liste.getJSONObject(it) }.filter { it.getInt("code") > BuildConfig.VERSION_CODE && it.optString("texte").isNotBlank() }
        val texte = SpannableStringBuilder()
        for (version in versions) {
            if (texte.isNotEmpty()) texte.append("\n\n")
            if (versions.size > 1) texte.append(ecran.getString(R.string.maj_version, version.getString("version")), StyleSpan(Typeface.BOLD), 0).append("\n")
            texte.append(version.getString("texte").trim().replace(Regex("(?m)^[-*] "), "•\u00a0"))
        }
        return texte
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

    private fun reporter() = reglages.edit().putLong("plusTard", System.currentTimeMillis() + RAPPEL).apply()

    private fun afficher(demande: Intent) {
        try {
            ecran.startActivity(demande)
        } catch (e: ActivityNotFoundException) {
            Log.w("MiseAJour", e.toString())
        }
    }

    /** Réponse d'Android après une demande d'installation. En cas de succès, c'est déjà la nouvelle version qui la reçoit. */
    class Suite : BroadcastReceiver() {
        override fun onReceive(contexte: Context, reponse: Intent) {
            val reglages = contexte.getSharedPreferences("maj", Context.MODE_PRIVATE)
            if (reponse.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, 0) != reglages.getInt("session", 0)) return
            when (val etat = reponse.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_SUCCESS -> return   // Android interdit à une application de se rouvrir elle-même
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {   // Android veut quand même l'accord de l'utilisateur : sa question s'affiche, ou attend le retour à l'écran
                    @Suppress("DEPRECATION")
                    question = reponse.getParcelableExtra(Intent.EXTRA_INTENT)
                    posee = false
                    visible?.remontrer()
                }
                // L'utilisateur a refusé, souvent sans le vouloir : le gros bouton de Play Protect, c'est « OK », et il annule tout
                PackageInstaller.STATUS_FAILURE_ABORTED -> terminer(travail, Souci.ANNULEE)
                PackageInstaller.STATUS_FAILURE_STORAGE -> terminer(travail, Souci.PLACE)
                else -> {
                    Log.w("MiseAJour", "refusée ($etat) : ${reponse.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)}")
                    terminer(travail, Souci.REFUS)
                }
            }
        }
    }

    /** Commun à toute l'application : Android peut recréer l'écran pendant un téléchargement. Modifié seulement sur le fil de l'écran. */
    private companion object {
        /** Celle qui est à l'écran, s'il y en a une. */
        var visible: MiseAJour? = null
        var disponible: Version? = null
        var travail: Travail? = null
        var souci: Souci? = null
        /** Question d'Android encore sans réponse. Elle est posée dès que l'application est à l'écran. */
        var question: Intent? = null
        var posee = false
        var recherche = false
        var verifiee = 0L

        /** Ce travail est fini, bien ou mal. Annulé par l'utilisateur, il ne doit plus rien afficher. */
        fun terminer(fini: Travail?, probleme: Souci?) {
            if (fini !== travail) return
            travail = null
            question = null
            souci = probleme
            visible?.remontrer()
        }

        const val INSTALLATION = 101
        const val TAILLE_HABITUELLE = 4_500_000L
        const val DELAI_VERIFICATION = 10 * 60_000L
        const val DELAI_AUTORISATION = 3_600_000L
        const val ATTENTE = 10_000L
        const val RAPPEL = 24 * 3_600_000L
    }
}

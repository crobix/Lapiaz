import java.util.Properties

plugins { id("com.android.application") }

/** Clé qui signe les versions publiées depuis cet ordinateur. Jamais dans le dépôt. GitHub signe de son côté : voir .github/workflows/publier.yml */
val signature = Properties().apply {
    val fichier = File(System.getenv("HOME") ?: "", ".config/relief-hiver/signature.properties")
    if (fichier.exists()) fichier.inputStream().use { load(it) }
}

/** Donnée par l'étiquette git au moment de publier : v0.7 devient -PversionAppli=0.7. */
val versionAppli = providers.gradleProperty("versionAppli").getOrElse("0.0.1")
/** Android compare ce code, déduit de la version : 0.7 donne 700, 1.2.3 donne 10203. */
val codeAppli = (versionAppli.split(".").map { it.toInt() } + 0).let {
    require(it.size in 3..4 && it.drop(1).all { n -> n < 100 }) { "Version attendue : 0.7 ou 0.7.1" }
    it[0] * 10_000 + it[1] * 100 + it[2]
}

android {
    namespace = "app.reliefhiver"
    compileSdk { version = release(36) { minorApiLevel = 1 } }
    defaultConfig {
        applicationId = "app.reliefhiver"
        minSdk = 29
        targetSdk = 36
        versionCode = codeAppli
        versionName = versionAppli
    }
    signingConfigs {
        if (!signature.isEmpty) create("publication") {
            storeFile = file(signature.getProperty("fichier"))
            storePassword = signature.getProperty("motDePasse")
            keyAlias = signature.getProperty("nom")
            keyPassword = signature.getProperty("motDePasse")
        }
    }
    buildTypes {
        release {
            signingConfig = signingConfigs.findByName("publication")
            buildConfigField("String", "VERSIONS", "\"https://github.com/${providers.gradleProperty("depot").get()}/releases\"")
        }
        // Version d'essai : s'installe à côté de la vraie. Mise à jour coupée, sauf avec -Pversions=http://127.0.0.1:8123 pour l'essayer
        debug {
            applicationIdSuffix = ".essai"
            versionNameSuffix = "-essai"
            buildConfigField("String", "VERSIONS", "\"${providers.gradleProperty("versions").getOrElse("")}\"")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }
    buildFeatures { buildConfig = true }
}

/** Reprend la carte (index.html, pistes.js et rando.js, à la racine du projet) et remplace les adresses internet de MapLibre et de la police par des fichiers de l'application. */
abstract class PreparerCarte : DefaultTask() {
    @get:InputFile abstract val page: RegularFileProperty
    @get:InputFiles abstract val donnees: ConfigurableFileCollection
    @get:InputDirectory abstract val fichiers: DirectoryProperty
    @get:OutputDirectory abstract val sortie: DirectoryProperty

    @TaskAction fun preparer() {
        var html = page.get().asFile.readText()
        fun remplacer(motif: String, par: String) {
            val trouves = Regex(motif).findAll(html).count()
            check(trouves == 1) { "index.html a changé : « $motif » trouvé $trouves fois au lieu d'une" }
            html = html.replace(Regex(motif), Regex.escapeReplacement(par))
        }
        remplacer("""<link rel="preconnect" href="https://fonts\.gstatic\.com"[^>]*>\n""", "")
        remplacer("""<link rel="stylesheet" href="https://fonts\.googleapis\.com[^>]*>""", """<link rel="stylesheet" href="police/barlow.css">""")
        // La page doit demander la même version de MapLibre que celle livrée dans carte/
        val version = Regex("""blob/v([\d.]+)/""").find(fichiers.get().asFile.resolve("maplibre-gl.mjs").readText())!!.groupValues[1].replace(".", "\\.")
        remplacer("""https://cdn\.jsdelivr\.net/npm/maplibre-gl@$version/dist/maplibre-gl\.css""", "maplibre-gl.css")
        remplacer("""https://cdn\.jsdelivr\.net/npm/maplibre-gl@$version/dist/maplibre-gl\.mjs""", "./maplibre-gl.mjs")
        val dossier = sortie.get().asFile
        dossier.deleteRecursively()
        fichiers.get().asFile.copyRecursively(dossier)
        dossier.resolve("index.html").writeText(html)
        donnees.forEach { it.copyTo(dossier.resolve(it.name)) }
    }
}

val preparerCarte = tasks.register<PreparerCarte>("preparerCarte") {
    page.set(rootProject.layout.projectDirectory.file("../index.html"))
    donnees.from(rootProject.layout.projectDirectory.files("../pistes.js", "../rando.js"))
    fichiers.set(rootProject.layout.projectDirectory.dir("carte"))
}
androidComponents.onVariants { it.sources.assets?.addGeneratedSourceDirectory(preparerCarte, PreparerCarte::sortie) }

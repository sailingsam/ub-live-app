import java.util.Properties

plugins {
  id("com.android.application")
}

val keystoreProps = Properties().apply {
  val f = rootProject.file("keystore.properties")
  if (f.exists()) f.inputStream().use { load(it) }
}

android {
  namespace = "com.uniqueboutique.live"
  compileSdk = 36

  defaultConfig {
    applicationId = "com.uniqueboutique.live"
    minSdk = 24
    targetSdk = 35
    versionCode = 12
    versionName = "1.4.0"
  }
  signingConfigs {
    if (keystoreProps.containsKey("storeFile")) {
      create("release") {
        storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
        storePassword = keystoreProps.getProperty("storePassword")
        keyAlias = keystoreProps.getProperty("keyAlias")
        keyPassword = keystoreProps.getProperty("keyPassword")
      }
    }
  }
  buildTypes {
    release {
      isMinifyEnabled = false
      signingConfigs.findByName("release")?.let { signingConfig = it }
    }
  }
  buildFeatures {
    buildConfig = true
    viewBinding = true
  }
  compileOptions {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
  }
  testOptions {
    unitTests.isReturnDefaultValues = true
  }
}

kotlin {
  jvmToolchain(17)
}

dependencies {
  implementation("com.github.pedroSG94.RootEncoder:library:2.8.2")
  implementation("androidx.appcompat:appcompat:1.7.1")
  implementation("androidx.core:core-ktx:1.16.0")
  implementation("com.google.android.material:material:1.12.0")
  implementation("androidx.constraintlayout:constraintlayout:2.2.1")
  implementation("androidx.webkit:webkit:1.13.0")
  implementation("com.google.android.gms:play-services-auth:21.3.0")
  testImplementation("junit:junit:4.13.2")
  testImplementation("org.json:json:20240303")
}

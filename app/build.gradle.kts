plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android {
 namespace="com.haodaer.cinema.live"; compileSdk=34
 defaultConfig { applicationId="com.haodaer.cinema.live"; minSdk=23; targetSdk=34; versionCode=9; versionName="0.3.6-live" }
 signingConfigs { create("release") {
   storeFile=file(System.getenv("JIBO_KEYSTORE") ?: "release.jks")
   storePassword=System.getenv("JIBO_KEYSTORE_PASS") ?: ""
   keyAlias="jibo-release"
   keyPassword=System.getenv("JIBO_KEYSTORE_PASS") ?: ""
 } }
 buildTypes { release { isMinifyEnabled=false; signingConfig=signingConfigs.getByName("release") }; debug { isMinifyEnabled=false } }
 buildFeatures { compose=true }; composeOptions { kotlinCompilerExtensionVersion="1.4.6" }
 compileOptions { sourceCompatibility=JavaVersion.VERSION_17; targetCompatibility=JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget="17" }
 packaging { resources { excludes+="/META-INF/{AL2.0,LGPL2.1}" }; dex { useLegacyPackaging=true } }
}
dependencies {
 val bom=platform("androidx.compose:compose-bom:2023.10.01"); implementation(bom)
 implementation("androidx.compose.ui:ui"); implementation("androidx.compose.ui:ui-graphics")
 implementation("androidx.compose.material3:material3"); implementation("androidx.activity:activity-compose:1.8.1")
 implementation("androidx.core:core-ktx:1.12.0"); implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
 implementation("androidx.media3:media3-exoplayer:1.2.0"); implementation("androidx.media3:media3-ui:1.2.0"); implementation("androidx.media3:media3-common:1.2.0"); implementation("androidx.media3:media3-exoplayer-hls:1.2.0")
}

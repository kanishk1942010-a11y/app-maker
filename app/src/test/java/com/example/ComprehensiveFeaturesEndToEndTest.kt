package com.example

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.engine.aab.ElfAlignmentChecker
import com.example.engine.analyzer.AndroidProjectAnalyzer
import com.example.engine.build.BuildPreflight
import com.example.engine.build.LocalBuildEngine
import com.example.engine.gradle.ArtifactVerifier
import com.example.engine.signing.LocalApkSigner
import com.example.engine.signing.LocalSigningKeyManager
import com.example.engine.toolchain.LocalToolchainManager
import com.example.model.BuildCapabilityTier
import com.example.model.BuildStatusState
import com.example.model.SelectedZipInfo
import com.example.model.StageStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * End-to-end verification suite producing real signed APKs, AABs, build logs,
 * DEX checks, SHA-256 hashes, and honest cloud-routing diagnostics under EVIDENCE/.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ComprehensiveFeaturesEndToEndTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun evidenceRoot(): File {
        val candidate = listOf(File("EVIDENCE"), File("../EVIDENCE")).firstOrNull { it.parentFile?.isDirectory == true }
            ?: File("EVIDENCE")
        val target = if (File("app/build.gradle.kts").isFile) File("EVIDENCE") else File("../EVIDENCE")
        return target.apply { mkdirs() }
    }

    @Test
    fun `safe args kotlin project generates compiles and packages Directions and Args in signed apk and aab`() = runBlocking {
        val zipBytes = createZipBytes(
            "settings.gradle.kts" to """
                rootProject.name = "SafeArgsDemo"
                include(":app")
            """.trimIndent().toByteArray(),
            "build.gradle.kts" to """
                plugins {
                    id("com.android.application") version "8.9.1" apply false
                    id("androidx.navigation.safeargs.kotlin") version "2.8.5" apply false
                }
            """.trimIndent().toByteArray(),
            "gradle.properties" to "android.useAndroidX=true\n".toByteArray(),
            "app/build.gradle.kts" to """
                plugins {
                    id("com.android.application")
                    id("androidx.navigation.safeargs.kotlin")
                }
                android {
                    namespace = "com.demo.safeargs"
                    compileSdk = 36
                    defaultConfig {
                        applicationId = "com.demo.safeargs"
                        minSdk = 24
                        targetSdk = 36
                        versionCode = 1
                        versionName = "1.0.0"
                    }
                }
            """.trimIndent().toByteArray(),
            "app/src/main/AndroidManifest.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                    <application android:label="@string/app_name">
                        <activity android:name=".MainActivity" android:exported="true">
                            <intent-filter>
                                <action android:name="android.intent.action.MAIN" />
                                <category android:name="android.intent.category.LAUNCHER" />
                            </intent-filter>
                        </activity>
                    </application>
                </manifest>
            """.trimIndent().toByteArray(),
            "app/src/main/res/values/strings.xml" to """
                <resources>
                    <string name="app_name">SafeArgsDemo</string>
                </resources>
            """.trimIndent().toByteArray(),
            "app/src/main/res/navigation/nav_graph.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <navigation xmlns:android="http://schemas.android.com/apk/res/android"
                    xmlns:app="http://schemas.android.com/apk/res-auto"
                    android:id="@+id/nav_graph"
                    app:startDestination="@id/homeFragment">
                    <action
                        android:id="@+id/action_global_settings"
                        app:destination="@id/settingsFragment" />
                    <fragment
                        android:id="@+id/homeFragment"
                        android:name="com.demo.safeargs.HomeFragment">
                        <action
                            android:id="@+id/action_home_to_detail"
                            app:destination="@id/detailFragment" />
                    </fragment>
                    <fragment
                        android:id="@+id/detailFragment"
                        android:name="com.demo.safeargs.DetailFragment">
                        <argument
                            android:name="userId"
                            app:argType="string" />
                        <argument
                            android:name="count"
                            app:argType="integer"
                            android:defaultValue="1" />
                        <argument
                            android:name="isPremium"
                            app:argType="boolean"
                            android:defaultValue="false" />
                    </fragment>
                    <fragment
                        android:id="@+id/settingsFragment"
                        android:name="com.demo.safeargs.SettingsFragment" />
                </navigation>
            """.trimIndent().toByteArray(),
            "app/src/main/java/com/demo/safeargs/MainActivity.kt" to """
                package com.demo.safeargs

                import android.app.Activity
                import android.os.Bundle
                import android.widget.TextView

                class MainActivity : Activity() {
                    override fun onCreate(savedInstanceState: Bundle?) {
                        super.onCreate(savedInstanceState)
                        val action = HomeFragmentDirections.actionHomeToDetail("u42", 7, true)
                        val globalAction = NavGraphDirections.actionGlobalSettings()
                        val built = DetailFragmentArgs.Builder("u42")
                            .setCount(7)
                            .setIsPremium(true)
                            .build()
                        val parsed = DetailFragmentArgs.fromBundle(built.toBundle())
                        val tv = TextView(this)
                        tv.text = "SafeArgs ok: " + parsed.userId + " #" + parsed.count + " action=" + action.actionId + " global=" + globalAction.actionId
                        setContentView(tv)
                    }
                }
            """.trimIndent().toByteArray()
        )

        val artifacts = runFullBuildAndSaveEvidence("safe_args", "SafeArgsDemo.zip", zipBytes)
        assertTrue("SafeArgs log missing generation summary", artifacts.logs.contains("SafeArgs: generated"))
        assertTrue("DEX missing HomeFragmentDirections", dexContainsToken(artifacts.debugApk, "HomeFragmentDirections"))
        assertTrue("DEX missing DetailFragmentArgs", dexContainsToken(artifacts.debugApk, "DetailFragmentArgs"))
        assertTrue("DEX missing NavGraphDirections", dexContainsToken(artifacts.debugApk, "NavGraphDirections"))
        assertTrue("DEX missing NavDirections interface", dexContainsToken(artifacts.debugApk, "androidx/navigation/NavDirections"))
    }

    @Test
    fun `databinding groovy dsl project strips layout compiles bindings and warns honestly on two-way`() = runBlocking {
        val zipBytes = createZipBytes(
            "settings.gradle" to """
                rootProject.name = 'DataBindingDemo'
                include ':app'
            """.trimIndent().toByteArray(),
            "build.gradle" to """
                plugins {
                    id 'com.android.application' version '8.9.1' apply false
                }
            """.trimIndent().toByteArray(),
            "app/build.gradle" to """
                plugins {
                    id 'com.android.application'
                }
                android {
                    namespace 'com.demo.databinding'
                    compileSdk 36
                    defaultConfig {
                        applicationId 'com.demo.databinding'
                        minSdk 24
                        targetSdk 36
                        versionCode 1
                        versionName '1.0'
                    }
                    buildFeatures {
                        dataBinding true
                    }
                }
            """.trimIndent().toByteArray(),
            "app/src/main/AndroidManifest.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                    <application android:label="@string/app_name">
                        <activity android:name=".MainActivity" android:exported="true">
                            <intent-filter>
                                <action android:name="android.intent.action.MAIN" />
                                <category android:name="android.intent.category.LAUNCHER" />
                            </intent-filter>
                        </activity>
                    </application>
                </manifest>
            """.trimIndent().toByteArray(),
            "app/src/main/res/values/strings.xml" to """
                <resources>
                    <string name="app_name">DataBindingDemo</string>
                </resources>
            """.trimIndent().toByteArray(),
            "app/src/main/res/layout/activity_profile.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <layout xmlns:android="http://schemas.android.com/apk/res/android">
                    <data>
                        <import type="android.view.View" />
                        <variable name="user" type="com.demo.databinding.UserProfile" />
                        <variable name="isVisible" type="boolean" />
                        <variable name="handler" type="com.demo.databinding.ClickHandler" />
                    </data>
                    <LinearLayout
                        android:layout_width="match_parent"
                        android:layout_height="match_parent"
                        android:orientation="vertical">
                        <TextView
                            android:id="@+id/tvName"
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"
                            android:text="@{user.name}"
                            android:visibility="@{isVisible ? View.VISIBLE : View.GONE}" />
                        <TextView
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"
                            android:text="@{user.score}" />
                        <Button
                            android:id="@+id/btnSave"
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"
                            android:enabled="@{user.active}"
                            android:onClick="@{() -> handler.onSave()}"
                            android:text="Save" />
                        <EditText
                            android:id="@+id/etBio"
                            android:layout_width="match_parent"
                            android:layout_height="wrap_content"
                            android:text="@={user.bio}" />
                    </LinearLayout>
                </layout>
            """.trimIndent().toByteArray(),
            "app/src/main/java/com/demo/databinding/MainActivity.kt" to """
                package com.demo.databinding

                import android.app.Activity
                import android.os.Bundle
                import com.demo.databinding.databinding.ActivityProfileBinding

                data class UserProfile(
                    val name: String,
                    val score: Int,
                    val isActive: Boolean,
                    val bio: String
                )

                class ClickHandler {
                    fun onSave() {}
                }

                class MainActivity : Activity() {
                    override fun onCreate(savedInstanceState: Bundle?) {
                        super.onCreate(savedInstanceState)
                        val binding = ActivityProfileBinding.inflate(layoutInflater)
                        setContentView(binding.root)
                        binding.setUser(UserProfile("Ada", 99, true, "Engineer"))
                        binding.setIsVisible(true)
                        binding.setHandler(ClickHandler())
                        binding.executeBindings()
                    }
                }
            """.trimIndent().toByteArray()
        )

        val artifacts = runFullBuildAndSaveEvidence("databinding", "DataBindingDemo.zip", zipBytes)
        assertTrue("DataBinding log missing generation line", artifacts.logs.contains("DataBinding: stripped"))
        assertTrue("DataBinding log must warn honestly on two-way @={}", artifacts.logs.contains("Two-way binding"))
        assertTrue("DEX missing ActivityProfileBinding", dexContainsToken(artifacts.debugApk, "ActivityProfileBinding"))
        assertTrue("DEX missing UserProfile", dexContainsToken(artifacts.debugApk, "UserProfile"))
    }

    @Test
    fun `java only project with both databinding and safe args compiles via ECJ cleanly`() = runBlocking {
        val zipBytes = createZipBytes(
            "settings.gradle" to "rootProject.name = 'JavaDbSafeArgs'\ninclude ':app'\n".toByteArray(),
            "build.gradle" to "plugins { id 'com.android.application' version '8.9.1' apply false }\n".toByteArray(),
            "app/build.gradle" to """
                plugins {
                    id 'com.android.application'
                    id 'androidx.navigation.safeargs'
                }
                android {
                    namespace 'com.demo.javadbsa'
                    compileSdk 36
                    defaultConfig {
                        applicationId 'com.demo.javadbsa'
                        minSdk 24
                        targetSdk 36
                        versionCode 1
                        versionName '1.0'
                    }
                    buildFeatures {
                        dataBinding {
                            enabled true
                        }
                    }
                }
            """.trimIndent().toByteArray(),
            "app/src/main/AndroidManifest.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                    <application android:label="@string/app_name">
                        <activity android:name=".MainActivity" android:exported="true">
                            <intent-filter>
                                <action android:name="android.intent.action.MAIN" />
                                <category android:name="android.intent.category.LAUNCHER" />
                            </intent-filter>
                        </activity>
                    </application>
                </manifest>
            """.trimIndent().toByteArray(),
            "app/src/main/res/values/strings.xml" to "<resources><string name=\"app_name\">JavaDbSafeArgs</string></resources>".toByteArray(),
            "app/src/main/res/navigation/main_nav.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <navigation xmlns:android="http://schemas.android.com/apk/res/android"
                    xmlns:app="http://schemas.android.com/apk/res-auto"
                    android:id="@+id/main_nav"
                    app:startDestination="@id/listFragment">
                    <fragment android:id="@+id/listFragment" android:name="com.demo.javadbsa.ListFragment">
                        <action android:id="@+id/action_open_item" app:destination="@id/itemFragment" />
                    </fragment>
                    <fragment android:id="@+id/itemFragment" android:name="com.demo.javadbsa.ItemFragment">
                        <argument android:name="itemId" app:argType="integer" />
                    </fragment>
                </navigation>
            """.trimIndent().toByteArray(),
            "app/src/main/res/layout/activity_java.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <layout xmlns:android="http://schemas.android.com/apk/res/android">
                    <data>
                        <variable name="model" type="com.demo.javadbsa.ItemModel" />
                    </data>
                    <LinearLayout android:layout_width="match_parent" android:layout_height="match_parent" android:orientation="vertical">
                        <TextView android:id="@+id/tvTitle" android:layout_width="wrap_content" android:layout_height="wrap_content" android:text="@{model.title}" />
                        <CheckBox android:id="@+id/cbReady" android:layout_width="wrap_content" android:layout_height="wrap_content" android:checked="@{model.ready}" />
                    </LinearLayout>
                </layout>
            """.trimIndent().toByteArray(),
            "app/src/main/java/com/demo/javadbsa/ItemModel.java" to """
                package com.demo.javadbsa;
                public class ItemModel {
                    private final String title;
                    private final boolean ready;
                    public ItemModel(String title, boolean ready) {
                        this.title = title;
                        this.ready = ready;
                    }
                    public String getTitle() { return title; }
                    public boolean isReady() { return ready; }
                }
            """.trimIndent().toByteArray(),
            "app/src/main/java/com/demo/javadbsa/MainActivity.java" to """
                package com.demo.javadbsa;
                import android.app.Activity;
                import android.os.Bundle;
                import com.demo.javadbsa.databinding.ActivityJavaBinding;
                public class MainActivity extends Activity {
                    @Override
                    protected void onCreate(Bundle savedInstanceState) {
                        super.onCreate(savedInstanceState);
                        ActivityJavaBinding binding = ActivityJavaBinding.inflate(getLayoutInflater());
                        binding.setModel(new ItemModel("Hello ECJ", true));
                        setContentView(binding.getRoot());
                        ListFragmentDirections.actionOpenItem(123);
                        ItemFragmentArgs args = new ItemFragmentArgs.Builder(123).build();
                        binding.tvTitle.setText(binding.getModel().getTitle() + " #" + args.getItemId());
                    }
                }
            """.trimIndent().toByteArray()
        )

        val artifacts = runFullBuildAndSaveEvidence("java_db_safeargs", "JavaDbSafeArgs.zip", zipBytes)
        assertTrue("DEX missing ActivityJavaBinding", dexContainsToken(artifacts.debugApk, "ActivityJavaBinding"))
        assertTrue("DEX missing ListFragmentDirections", dexContainsToken(artifacts.debugApk, "ListFragmentDirections"))
        assertTrue("DEX missing ItemFragmentArgs", dexContainsToken(artifacts.debugApk, "ItemFragmentArgs"))
    }

    @Test
    fun `multimodule groovy project with product flavors buildconfig and viewbinding builds signed apk and aab`() = runBlocking {
        val zipBytes = createZipBytes(
            "settings.gradle" to """
                rootProject.name = 'MultiModFlavorDemo'
                include ':app', ':core'
            """.trimIndent().toByteArray(),
            "build.gradle" to "plugins { id 'com.android.application' version '8.9.1' apply false; id 'com.android.library' version '8.9.1' apply false }\n".toByteArray(),
            "core/build.gradle" to """
                plugins { id 'com.android.library' }
                android {
                    namespace 'com.demo.core'
                    compileSdk 36
                }
            """.trimIndent().toByteArray(),
            "core/src/main/AndroidManifest.xml" to "<manifest package=\"com.demo.core\" />".toByteArray(),
            "core/src/main/res/values/strings.xml" to "<resources><string name=\"core_label\">FromCoreModule</string></resources>".toByteArray(),
            "core/src/main/java/com/demo/core/Greeter.java" to """
                package com.demo.core;
                public class Greeter {
                    public static String greet(String target) { return "Hi " + target; }
                }
            """.trimIndent().toByteArray(),
            "app/build.gradle" to """
                plugins { id 'com.android.application' }
                android {
                    namespace 'com.demo.multimod'
                    compileSdk 36
                    defaultConfig {
                        applicationId 'com.demo.multimod'
                        minSdk 24
                        targetSdk 36
                        versionCode 2
                        versionName '2.0'
                        buildConfigField "String", "API_URL", "\"https://api.example.com\""
                    }
                    flavorDimensions "tier"
                    productFlavors {
                        free { dimension "tier" }
                        paid { dimension "tier" }
                    }
                    buildFeatures {
                        viewBinding true
                    }
                }
                dependencies {
                    implementation project(':core')
                }
            """.trimIndent().toByteArray(),
            "app/src/main/AndroidManifest.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                    <application android:label="@string/app_name">
                        <activity android:name=".MainActivity" android:exported="true">
                            <intent-filter>
                                <action android:name="android.intent.action.MAIN" />
                                <category android:name="android.intent.category.LAUNCHER" />
                            </intent-filter>
                        </activity>
                    </application>
                </manifest>
            """.trimIndent().toByteArray(),
            "app/src/main/res/values/strings.xml" to "<resources><string name=\"app_name\">MultiModDemo</string></resources>".toByteArray(),
            "app/src/main/res/layout/activity_main.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <LinearLayout xmlns:android="http://schemas.android.com/apk/res/android"
                    android:layout_width="match_parent"
                    android:layout_height="match_parent"
                    android:orientation="vertical">
                    <TextView android:id="@+id/tvCore" android:layout_width="wrap_content" android:layout_height="wrap_content" />
                </LinearLayout>
            """.trimIndent().toByteArray(),
            "app/src/main/java/com/demo/multimod/MainActivity.kt" to """
                package com.demo.multimod
                import android.app.Activity
                import android.os.Bundle
                import com.demo.core.Greeter
                import com.demo.multimod.databinding.ActivityMainBinding
                class MainActivity : Activity() {
                    override fun onCreate(savedInstanceState: Bundle?) {
                        super.onCreate(savedInstanceState)
                        val b = ActivityMainBinding.inflate(layoutInflater)
                        setContentView(b.root)
                        b.tvCore.text = Greeter.greet(getString(R.string.core_label)) + " " + BuildConfig.API_URL
                    }
                }
            """.trimIndent().toByteArray()
        )

        val artifacts = runFullBuildAndSaveEvidence("multimodule_flavors", "MultiModFlavorDemo.zip", zipBytes)
        assertTrue("DEX missing :core Greeter", dexContainsToken(artifacts.debugApk, "com/demo/core/Greeter"))
        assertTrue("DEX missing ActivityMainBinding", dexContainsToken(artifacts.debugApk, "ActivityMainBinding"))
        assertTrue("DEX missing BuildConfig.API_URL value", dexContainsToken(artifacts.debugApk, "https://api.example.com"))
    }

    @Test
    fun `honest cloud routing diagnostics cover ksp room hilt cmake ndk parcelize serialization elf alignment and self-source`() {
        val analyzer = AndroidProjectAnalyzer()
        val report = StringBuilder()
        val tmpRoot = File(context.cacheDir, "diag_checks_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            // 1. KSP + Room + Hilt
            val kspProj = File(tmpRoot, "ksp_room").apply { mkdirs() }
            File(kspProj, "settings.gradle.kts").writeText("rootProject.name = \"KspRoom\"\ninclude(\":app\")")
            File(kspProj, "app/src/main/java/com/demo/ksp").apply { mkdirs() }
                .let { File(it, "Main.kt").writeText("package com.demo.ksp\nclass Main") }
            File(kspProj, "app/build.gradle.kts").writeText(
                """
                plugins {
                    id("com.android.application")
                    id("com.google.devtools.ksp")
                }
                android { namespace = "com.demo.ksp"; compileSdk = 36 }
                dependencies {
                    ksp("androidx.room:room-compiler:2.6.1")
                    ksp("com.google.dagger:hilt-compiler:2.51")
                }
                """.trimIndent()
            )
            val kspInfo = analyzer.analyze(kspProj)
            val kspIssues = BuildPreflight.checkAnnotationProcessing(kspInfo)
            assertEquals(BuildCapabilityTier.CLOUD_REQUIRED, kspInfo.buildRequirements?.capabilityTier)
            assertTrue(kspIssues.any { it.code == "ANNOTATION_PROCESSING_UNSUPPORTED" && it.severity == BuildPreflight.Severity.BLOCK })
            report.appendLine("KSP/Room/Hilt: tier=${kspInfo.buildRequirements?.capabilityTier}, issues=${kspIssues.map { "${it.code}:${it.severity}" }}")

            // 2. CMake / NDK
            val ndkProj = File(tmpRoot, "ndk_proj").apply { mkdirs() }
            File(ndkProj, "settings.gradle.kts").writeText("rootProject.name = \"NdkApp\"\ninclude(\":app\")")
            File(ndkProj, "app/src/main/cpp").apply { mkdirs() }
                .let { File(it, "CMakeLists.txt").writeText("cmake_minimum_required(VERSION 3.22.1)\nadd_library(native SHARED native.cpp)") }
            File(ndkProj, "app/build.gradle.kts").writeText(
                """
                plugins { id("com.android.application") }
                android {
                    namespace = "com.demo.ndk"
                    compileSdk = 36
                    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt") } }
                }
                """.trimIndent()
            )
            val ndkInfo = analyzer.analyze(ndkProj)
            assertTrue(ndkInfo.usesCmakeOrNdk)
            assertTrue(BuildPreflight.requiresCloudBuild(ndkInfo))
            assertEquals(BuildCapabilityTier.CLOUD_REQUIRED, ndkInfo.buildRequirements?.capabilityTier)
            report.appendLine("CMake/NDK: usesCmakeOrNdk=${ndkInfo.usesCmakeOrNdk}, tier=${ndkInfo.buildRequirements?.capabilityTier}, reasons=${ndkInfo.buildRequirements?.desktopOnlyReasons}")

            // 3. Parcelize & kotlinx.serialization
            val plugProj = File(tmpRoot, "plugins_proj").apply { mkdirs() }
            File(plugProj, "settings.gradle.kts").writeText("rootProject.name = \"PlugApp\"\ninclude(\":app\")")
            File(plugProj, "app").mkdirs()
            File(plugProj, "app/build.gradle.kts").writeText(
                """
                plugins {
                    id("com.android.application")
                    id("kotlin-parcelize")
                    id("org.jetbrains.kotlin.plugin.serialization")
                }
                android { namespace = "com.demo.plug"; compileSdk = 36 }
                """.trimIndent()
            )
            val plugInfo = analyzer.analyze(plugProj)
            val plugIssues = BuildPreflight.checkUnsupportedFeatures(plugInfo)
            assertTrue(plugIssues.any { it.code == "PARCELIZE_UNSUPPORTED" && it.severity == BuildPreflight.Severity.BLOCK })
            assertTrue(plugIssues.any { it.code == "KOTLIN_SERIALIZATION_UNSUPPORTED" && it.severity == BuildPreflight.Severity.BLOCK })
            report.appendLine("Parcelize/Serialization: issues=${plugIssues.map { "${it.code}:${it.severity}" }}")

            // 4. DataBinding + SafeArgs are NOT cloud-required anymore!
            val localDbSa = File(tmpRoot, "db_sa_local").apply { mkdirs() }
            File(localDbSa, "settings.gradle").writeText("rootProject.name = 'LocalDbSa'\ninclude ':app'")
            File(localDbSa, "app").mkdirs()
            File(localDbSa, "app/build.gradle").writeText(
                """
                plugins {
                    id 'com.android.application'
                    id 'androidx.navigation.safeargs.kotlin'
                }
                android {
                    namespace 'com.demo.localdbsa'
                    compileSdk 36
                    buildFeatures {
                        dataBinding true
                        viewBinding true
                    }
                }
                """.trimIndent()
            )
            val localDbSaInfo = analyzer.analyze(localDbSa)
            assertTrue(localDbSaInfo.usesDataBinding)
            assertTrue(localDbSaInfo.usesViewBinding)
            assertTrue(localDbSaInfo.usesSafeArgs)
            assertEquals(BuildCapabilityTier.LOCAL_COMPATIBLE, localDbSaInfo.buildRequirements?.capabilityTier)
            assertFalse(BuildPreflight.requiresCloudBuild(localDbSaInfo))
            report.appendLine("DataBinding+ViewBinding+SafeArgs(Groovy): tier=${localDbSaInfo.buildRequirements?.capabilityTier}, requiresCloud=${BuildPreflight.requiresCloudBuild(localDbSaInfo)}")

            // 5. ELF 16 KB page alignment checker on synthetic arm64-v8a ELFs (4 KB vs 16 KB)
            val elf4k = createMinimalElf64(pAlign = 0x1000L)
            val elf16k = createMinimalElf64(pAlign = 0x4000L)
            val align4k = ElfAlignmentChecker.inspectMinLoadAlignment(elf4k)
            val align16k = ElfAlignmentChecker.inspectMinLoadAlignment(elf16k)
            assertTrue("4KB-aligned ELF must be below 16KB", align4k != null && align4k < ElfAlignmentChecker.REQUIRED_PAGE_ALIGNMENT)
            assertTrue("16KB-aligned ELF must meet 16KB", align16k != null && align16k >= ElfAlignmentChecker.REQUIRED_PAGE_ALIGNMENT)
            report.appendLine("ELF 16KB check: 4KB=$align4k (<${ElfAlignmentChecker.REQUIRED_PAGE_ALIGNMENT}), 16KB=$align16k (>=${ElfAlignmentChecker.REQUIRED_PAGE_ALIGNMENT})")

            // 6. Self-source detection on actual project build.gradle.kts
            val projectRoot = if (File("app/build.gradle.kts").isFile) File(".").canonicalFile else File("..").canonicalFile
            val selfInfo = analyzer.analyze(projectRoot)
            assertTrue("Builder self-source must be detected", selfInfo.isBuilderOwnSource)
            assertEquals(BuildCapabilityTier.CLOUD_REQUIRED, selfInfo.buildRequirements?.capabilityTier)
            report.appendLine("Self-source detection: isBuilderOwnSource=${selfInfo.isBuilderOwnSource}, markers=${selfInfo.ownSourceMarkers}, artPatchTasks=${selfInfo.artPatchTasks}, tier=${selfInfo.buildRequirements?.capabilityTier}")

            File(evidenceRoot(), "diagnostics_summary.txt").writeText(report.toString(), StandardCharsets.UTF_8)
        } finally {
            tmpRoot.deleteRecursively()
        }
    }

    @Test
    fun `parcelize kotlin project migrates expands array types clears stale cloud requirement and packages CREATOR`() = runBlocking {
        val zipBytes = createZipBytes(
            "settings.gradle.kts" to """
                rootProject.name = "ParcelizeDemo"
                include(":app")
            """.trimIndent().toByteArray(),
            "build.gradle.kts" to """
                plugins {
                    id("com.android.application") version "8.9.1" apply false
                }
            """.trimIndent().toByteArray(),
            "app/build.gradle.kts" to """
                plugins {
                    id("com.android.application")
                    id("kotlin-parcelize")
                }
                android {
                    namespace = "com.demo.parcelize"
                    compileSdk = 36
                    defaultConfig {
                        applicationId = "com.demo.parcelize"
                        minSdk = 24
                        targetSdk = 36
                        versionCode = 1
                        versionName = "1.0"
                    }
                }
            """.trimIndent().toByteArray(),
            "app/src/main/AndroidManifest.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                    <application android:label="@string/app_name">
                        <activity android:name=".MainActivity" android:exported="true">
                            <intent-filter>
                                <action android:name="android.intent.action.MAIN" />
                                <category android:name="android.intent.category.LAUNCHER" />
                            </intent-filter>
                        </activity>
                    </application>
                </manifest>
            """.trimIndent().toByteArray(),
            "app/src/main/res/values/strings.xml" to "<resources><string name=\"app_name\">ParcelizeDemo</string></resources>".toByteArray(),
            "app/src/main/java/com/demo/parcelize/MainActivity.kt" to """
                package com.demo.parcelize

                import android.app.Activity
                import android.os.Bundle
                import android.os.Parcelable
                import android.widget.TextView
                import kotlinx.parcelize.Parcelize

                @Parcelize
                data class UserPayload(
                    val id: Int,
                    val name: String,
                    val score: Long,
                    val active: Boolean,
                    val tags: List<String>,
                    val nums: IntArray,
                    val raw: ByteArray,
                    val labels: Array<String>,
                    val badge: Short,
                    val initial: Char
                ) : Parcelable

                class MainActivity : Activity() {
                    override fun onCreate(savedInstanceState: Bundle?) {
                        super.onCreate(savedInstanceState)
                        val p = UserPayload(
                            1, "Ada", 99L, true, listOf("eng"), intArrayOf(1, 2),
                            byteArrayOf(3, 4), arrayOf("A"), 7.toShort(), 'Z'
                        )
                        val tv = TextView(this)
                        tv.text = p.name + ":" + p.id + ":" + p.initial
                        setContentView(tv)
                    }
                }
            """.trimIndent().toByteArray()
        )

        val artifacts = runFullBuildAndSaveEvidence("parcelize", "ParcelizeDemo.zip", zipBytes)
        assertEquals(
            "Stale kotlin-parcelize cloud requirement must be cleared after full migration",
            BuildCapabilityTier.LOCAL_COMPATIBLE,
            artifacts.capabilityTier
        )
        assertFalse("usesParcelize must be false after full migration", artifacts.usesParcelize)
        assertTrue(
            "desktopOnlyReasons should no longer contain kotlin-parcelize: ${artifacts.desktopOnlyReasons}",
            artifacts.desktopOnlyReasons.none { it.contains("kotlin-parcelize", ignoreCase = true) }
        )
        assertTrue("DEX missing UserPayload", dexContainsToken(artifacts.debugApk, "UserPayload"))
        assertTrue("DEX missing Parcelable CREATOR", dexContainsToken(artifacts.debugApk, "CREATOR"))
    }

    @Test
    fun `two-way databinding wires listeners for mutable kotlin vars and compound expressions`() = runBlocking {
        val zipBytes = createZipBytes(
            "settings.gradle.kts" to """
                rootProject.name = "TwoWayDbDemo"
                include(":app")
            """.trimIndent().toByteArray(),
            "build.gradle.kts" to """
                plugins {
                    id("com.android.application") version "8.9.1" apply false
                }
            """.trimIndent().toByteArray(),
            "app/build.gradle.kts" to """
                plugins {
                    id("com.android.application")
                }
                android {
                    namespace = "com.demo.twoway"
                    compileSdk = 36
                    defaultConfig {
                        applicationId = "com.demo.twoway"
                        minSdk = 24
                        targetSdk = 36
                        versionCode = 1
                        versionName = "1.0"
                    }
                    buildFeatures {
                        dataBinding = true
                    }
                }
            """.trimIndent().toByteArray(),
            "app/src/main/AndroidManifest.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                    <application android:label="@string/app_name">
                        <activity android:name=".MainActivity" android:exported="true">
                            <intent-filter>
                                <action android:name="android.intent.action.MAIN" />
                                <category android:name="android.intent.category.LAUNCHER" />
                            </intent-filter>
                        </activity>
                    </application>
                </manifest>
            """.trimIndent().toByteArray(),
            "app/src/main/res/values/strings.xml" to "<resources><string name=\"app_name\">TwoWayDbDemo</string></resources>".toByteArray(),
            "app/src/main/res/layout/activity_form.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <layout xmlns:android="http://schemas.android.com/apk/res/android">
                    <data>
                        <variable name="vm" type="com.demo.twoway.FormModel" />
                    </data>
                    <LinearLayout
                        android:layout_width="match_parent"
                        android:layout_height="match_parent"
                        android:orientation="vertical">
                        <EditText
                            android:id="@+id/etNote"
                            android:layout_width="match_parent"
                            android:layout_height="wrap_content"
                            android:text="@={vm.note}" />
                        <CheckBox
                            android:id="@+id/cbAgreed"
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"
                            android:checked="@={vm.agreed}" />
                        <SeekBar
                            android:id="@+id/sbVolume"
                            android:layout_width="match_parent"
                            android:layout_height="wrap_content"
                            android:progress="@={vm.volume}" />
                        <Button
                            android:id="@+id/btnSubmit"
                            android:layout_width="wrap_content"
                            android:layout_height="wrap_content"
                            android:enabled='@{vm.agreed &amp;&amp; vm.note != ""}'
                            android:text="Submit" />
                    </LinearLayout>
                </layout>
            """.trimIndent().toByteArray(),
            "app/src/main/java/com/demo/twoway/MainActivity.kt" to """
                package com.demo.twoway

                import android.app.Activity
                import android.os.Bundle
                import com.demo.twoway.databinding.ActivityFormBinding

                class FormModel {
                    var note: String = ""
                    var agreed: Boolean = false
                    var volume: Int = 50
                }

                class MainActivity : Activity() {
                    override fun onCreate(savedInstanceState: Bundle?) {
                        super.onCreate(savedInstanceState)
                        val binding = ActivityFormBinding.inflate(layoutInflater)
                        setContentView(binding.root)
                        binding.setVm(FormModel())
                        binding.executeBindings()
                    }
                }
            """.trimIndent().toByteArray()
        )

        val artifacts = runFullBuildAndSaveEvidence("databinding_twoway", "TwoWayDbDemo.zip", zipBytes)
        assertTrue("DEX missing ActivityFormBinding", dexContainsToken(artifacts.debugApk, "ActivityFormBinding"))
        assertTrue("DEX missing TextWatcher two-way listener", dexContainsToken(artifacts.debugApk, "addTextChangedListener"))
        assertTrue("DEX missing OnCheckedChangeListener two-way listener", dexContainsToken(artifacts.debugApk, "setOnCheckedChangeListener"))
        assertTrue("DEX missing OnSeekBarChangeListener two-way listener", dexContainsToken(artifacts.debugApk, "setOnSeekBarChangeListener"))
        assertTrue("DEX missing mIsUpdatingBindings re-entrancy guard", dexContainsToken(artifacts.debugApk, "mIsUpdatingBindings"))
        assertTrue("DEX missing Objects.equals compound operator", dexContainsToken(artifacts.debugApk, "java/util/Objects"))
    }

    @Test
    fun `prebuilt native jniLibs are packaged in apk and aab and checked for 16KB elf alignment`() = runBlocking {
        val elf16kArm64 = createMinimalElf64(pAlign = 0x4000L, eMachine = 183)
        val elf4kX8664 = createMinimalElf64(pAlign = 0x1000L, eMachine = 62)

        val zipBytes = createZipBytes(
            "settings.gradle.kts" to """
                rootProject.name = "NativeSoDemo"
                include(":app")
            """.trimIndent().toByteArray(),
            "build.gradle.kts" to """
                plugins {
                    id("com.android.application") version "8.9.1" apply false
                }
            """.trimIndent().toByteArray(),
            "app/build.gradle.kts" to """
                plugins {
                    id("com.android.application")
                }
                android {
                    namespace = "com.demo.nativeso"
                    compileSdk = 36
                    defaultConfig {
                        applicationId = "com.demo.nativeso"
                        minSdk = 24
                        targetSdk = 36
                        versionCode = 1
                        versionName = "1.0"
                    }
                }
            """.trimIndent().toByteArray(),
            "app/src/main/AndroidManifest.xml" to """
                <?xml version="1.0" encoding="utf-8"?>
                <manifest xmlns:android="http://schemas.android.com/apk/res/android">
                    <application android:label="@string/app_name">
                        <activity android:name=".MainActivity" android:exported="true">
                            <intent-filter>
                                <action android:name="android.intent.action.MAIN" />
                                <category android:name="android.intent.category.LAUNCHER" />
                            </intent-filter>
                        </activity>
                    </application>
                </manifest>
            """.trimIndent().toByteArray(),
            "app/src/main/res/values/strings.xml" to "<resources><string name=\"app_name\">NativeSoDemo</string></resources>".toByteArray(),
            "app/src/main/jniLibs/arm64-v8a/libdemo.so" to elf16kArm64,
            "app/src/main/jniLibs/x86_64/libdemo.so" to elf4kX8664,
            "app/src/main/java/com/demo/nativeso/MainActivity.kt" to """
                package com.demo.nativeso
                import android.app.Activity
                import android.os.Bundle
                import android.widget.TextView
                class MainActivity : Activity() {
                    override fun onCreate(savedInstanceState: Bundle?) {
                        super.onCreate(savedInstanceState)
                        val tv = TextView(this)
                        tv.text = "Native SO packaged"
                        setContentView(tv)
                    }
                }
            """.trimIndent().toByteArray()
        )

        val artifacts = runFullBuildAndSaveEvidence("native_so", "NativeSoDemo.zip", zipBytes)
        ZipFile(artifacts.debugApk).use { zf ->
            assertNotNull("APK missing arm64-v8a/libdemo.so", zf.getEntry("lib/arm64-v8a/libdemo.so"))
            assertNotNull("APK missing x86_64/libdemo.so", zf.getEntry("lib/x86_64/libdemo.so"))
            val issues = ElfAlignmentChecker.scanApk(zf)
            assertTrue("arm64-v8a 16KB library must NOT be flagged: $issues", issues.none { it.abi == "arm64-v8a" })
            assertTrue("x86_64 4KB library MUST be flagged: $issues", issues.any { it.abi == "x86_64" && it.minLoadAlignBytes == 0x1000L })
        }
        ZipFile(artifacts.releaseAab).use { zf ->
            assertNotNull("AAB missing base/lib/arm64-v8a/libdemo.so", zf.getEntry("base/lib/arm64-v8a/libdemo.so"))
            assertNotNull("AAB missing base/lib/x86_64/libdemo.so", zf.getEntry("base/lib/x86_64/libdemo.so"))
            val issues = ElfAlignmentChecker.scanAab(zf)
            assertTrue("AAB arm64-v8a 16KB library must NOT be flagged: $issues", issues.none { it.abi == "arm64-v8a" })
            assertTrue("AAB x86_64 4KB library MUST be flagged: $issues", issues.any { it.abi == "x86_64" && it.minLoadAlignBytes == 0x1000L })
        }
    }

    private data class SavedArtifacts(
        val debugApk: File,
        val releaseApk: File,
        val releaseAab: File,
        val logs: String,
        val capabilityTier: BuildCapabilityTier?,
        val usesParcelize: Boolean,
        val desktopOnlyReasons: List<String>
    )

    private suspend fun runFullBuildAndSaveEvidence(
        evidenceSlug: String,
        zipName: String,
        zipBytes: ByteArray
    ): SavedArtifacts {
        val jniDir = listOf(File("src/main/jniLibs/x86_64"), File("app/src/main/jniLibs/x86_64"))
            .firstOrNull { File(it, "libaapt2.so").isFile }
            ?: error("x86_64/libaapt2.so not found")

        val inputZip = File(context.cacheDir, zipName).apply { writeBytes(zipBytes) }
        val signingMgr = LocalSigningKeyManager()
        val toolchainMgr = LocalToolchainManager(context, signingMgr, nativeLibDirOverride = jniDir)
        toolchainMgr.toolchainRootDir.deleteRecursively()

        val previousAbis = android.os.Build.SUPPORTED_ABIS
        org.robolectric.util.ReflectionHelpers.setStaticField(
            android.os.Build::class.java,
            "SUPPORTED_ABIS",
            arrayOf("x86_64", "arm64-v8a")
        )
        try {
            val engine = LocalBuildEngine(
                context = context,
                signingKeyManager = signingMgr,
                toolchainManager = toolchainMgr
            )
            engine.runBuild(SelectedZipInfo(Uri.fromFile(inputZip).toString(), zipName, inputZip.length()))
            val snap = engine.snapshot.value
            val logs = snap.logs.joinToString("\n")
            val evDir = File(evidenceRoot(), evidenceSlug).apply { deleteRecursively(); mkdirs() }
            File(evDir, "build.log").writeText(logs, StandardCharsets.UTF_8)

            assertTrue("[$evidenceSlug] Build failed: ${snap.statusState}\n$logs", snap.statusState is BuildStatusState.Succeeded)
            snap.stages.forEach { assertEquals("[$evidenceSlug] Stage ${it.stage}", StageStatus.DONE, it.status) }

            val result = (snap.statusState as BuildStatusState.Succeeded).result
            val verifier = ArtifactVerifier()
            val signer = LocalApkSigner()

            val debugOut = File(evDir, "app-debug.apk")
            val releaseOut = File(evDir, "app-release.apk")
            val aabOut = File(evDir, "app-release.aab")
            File(requireNotNull(result.debugApk).filePath).copyTo(debugOut, overwrite = true)
            File(requireNotNull(result.releaseApk).filePath).copyTo(releaseOut, overwrite = true)
            File(requireNotNull(result.releaseAab).filePath).copyTo(aabOut, overwrite = true)

            val dbgStruct = verifier.verifyApk(debugOut)
            val relStruct = verifier.verifyApk(releaseOut)
            val aabStruct = verifier.verifyAab(aabOut)
            assertTrue("Debug APK structural invalid: ${dbgStruct.reason}", dbgStruct.isValid)
            assertTrue("Release APK structural invalid: ${relStruct.reason}", relStruct.isValid)
            assertTrue("AAB structural invalid: ${aabStruct.reason}", aabStruct.isValid)

            val dbgSig = signer.verifySignedApk(debugOut)
            val relSig = signer.verifySignedApk(releaseOut)
            assertTrue("Debug APK sig invalid: ${dbgSig.errors}", dbgSig.verified)
            assertTrue("Release APK sig invalid: ${relSig.errors}", relSig.verified)
            assertNotNull(dbgSig.signerSha256)

            val jarsignerBin = File(System.getProperty("java.home"), "bin/jarsigner").takeIf { it.isFile && it.canExecute() }
            val jarVerifyLine = if (jarsignerBin != null) {
                val proc = ProcessBuilder(jarsignerBin.absolutePath, "-verify", aabOut.absolutePath)
                    .redirectErrorStream(true).start()
                val out = proc.inputStream.bufferedReader().readText().trim()
                val exit = proc.waitFor()
                assertEquals("jarsigner failed: $out", 0, exit)
                assertTrue("jarsigner not verified: $out", out.contains("jar verified", ignoreCase = true))
                "exit=$exit ${out.lineSequence().firstOrNull().orEmpty()}"
            } else "jarsigner_unavailable"

            File(evDir, "verification.txt").writeText(
                buildString {
                    appendLine("case=$evidenceSlug")
                    appendLine("debug_apk=${debugOut.name} bytes=${debugOut.length()} sha256=${sha256(debugOut)} dexCount=${dbgStruct.dexCount} sig=${dbgSig.schemeSummary} cert=${dbgSig.signerSha256}")
                    appendLine("release_apk=${releaseOut.name} bytes=${releaseOut.length()} sha256=${sha256(releaseOut)} dexCount=${relStruct.dexCount} sig=${relSig.schemeSummary} cert=${relSig.signerSha256}")
                    appendLine("release_aab=${aabOut.name} bytes=${aabOut.length()} sha256=${sha256(aabOut)} dexCount=${aabStruct.dexCount} jarsigner=$jarVerifyLine")
                },
                StandardCharsets.UTF_8
            )
            return SavedArtifacts(
                debugApk = debugOut,
                releaseApk = releaseOut,
                releaseAab = aabOut,
                logs = logs,
                capabilityTier = snap.detectedProject?.buildRequirements?.capabilityTier,
                usesParcelize = snap.detectedProject?.usesParcelize == true,
                desktopOnlyReasons = snap.detectedProject?.buildRequirements?.desktopOnlyReasons.orEmpty()
            )
        } finally {
            org.robolectric.util.ReflectionHelpers.setStaticField(
                android.os.Build::class.java,
                "SUPPORTED_ABIS",
                previousAbis
            )
            toolchainMgr.toolchainRootDir.deleteRecursively()
            inputZip.delete()
        }
    }

    private fun createMinimalElf64(pAlign: Long, eMachine: Short = 183): ByteArray {
        val buf = ByteBuffer.allocate(64 + 56).order(ByteOrder.LITTLE_ENDIAN)
        buf.put(0x7F).put('E'.code.toByte()).put('L'.code.toByte()).put('F'.code.toByte())
        buf.put(2) // ELFCLASS64
        buf.put(1) // ELFDATA2LSB
        buf.put(1) // EV_CURRENT
        buf.putShort(16, 3) // ET_DYN
        buf.putShort(18, eMachine) // EM_AARCH64=183, EM_X86_64=62
        buf.putLong(32, 64) // e_phoff
        buf.putShort(54, 56) // e_phentsize
        buf.putShort(56, 1) // e_phnum
        // PT_LOAD program header at offset 64
        buf.putInt(64, 1) // p_type = PT_LOAD
        buf.putLong(64 + 48, pAlign) // p_align
        return buf.array()
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(8192)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun dexContainsToken(apkFile: File, token: String): Boolean = ZipFile(apkFile).use { zf ->
        zf.entries().asSequence()
            .filter { it.name.matches(Regex("classes\\d*\\.dex")) }
            .any { entry ->
                String(zf.getInputStream(entry).readBytes(), StandardCharsets.ISO_8859_1).contains(token)
            }
    }

    private fun createZipBytes(vararg entries: Pair<String, ByteArray>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content)
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }
}

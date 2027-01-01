import java.util.Properties
import javax.inject.Inject
import org.gradle.process.ExecOperations

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

val hexagonSdkRoot: String? = System.getenv("HEXAGON_SDK_ROOT")
    ?.takeIf { it.isNotBlank() && File(it).isDirectory }
val hexagonToolsRoot: String? = System.getenv("HEXAGON_TOOLS_ROOT")
    ?.takeIf { it.isNotBlank() && File(it).isDirectory }
val hexagonSkelStagingDir = layout.buildDirectory.dir("intermediates/hexagon-htp-skels")

android {
    namespace = "com.bandmr.app"
    compileSdk = 37
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "com.bandmr.app"
        minSdk = 33
        targetSdk = 36
        versionCode = 42
        versionName = "0.1.40"

        ndk {
            // ONNX Runtime 네이티브가 ABI당 23~38MB다. 4종을 다 넣으면 APK가 100MB 이상 불어나는데,
            // armeabi-v7a(32비트)는 분리 추론이 잡는 3GB대 네이티브 힙을 담을 수 없고
            // x86/x86_64는 에뮬레이터 전용이다. minSdk 33 실기기는 전부 arm64-v8a.
            // (Apple Silicon 에뮬레이터도 arm64-v8a라 개발에 지장 없음)
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                abiFilters += "arm64-v8a"
                // Debug APK에서도 ggml Vulkan/CPU 추론·STFT가 Release 속도로 동작하도록 최적화한다
                arguments += "-DCMAKE_BUILD_TYPE=Release"
                if (hexagonSdkRoot != null) {
                    arguments += "-DHEXAGON_SDK_ROOT=$hexagonSdkRoot"
                    if (hexagonToolsRoot != null) {
                        arguments += "-DHEXAGON_TOOLS_ROOT=$hexagonToolsRoot"
                    }
                    arguments += "-DPREBUILT_LIB_DIR=android_aarch64"
                }
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    signingConfigs {
        if (keystoreProps.isNotEmpty()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps["storeFile"] as String)
                storePassword = keystoreProps["storePassword"] as String
                keyAlias = keystoreProps["keyAlias"] as String
                keyPassword = keystoreProps["keyPassword"] as String
            }
        }
    }

    buildTypes {
        debug {
            if (hexagonSdkRoot != null) {
                externalNativeBuild {
                    cmake {
                        arguments += "-DBANDMR_HTP_SKEL_OUT_DIR=${hexagonSkelStagingDir.get().dir("debug").asFile.absolutePath}"
                    }
                }
            }
        }
        release {
            isMinifyEnabled = false
            signingConfig = if (keystoreProps.isNotEmpty()) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            if (hexagonSdkRoot != null) {
                externalNativeBuild {
                    cmake {
                        arguments += "-DBANDMR_HTP_SKEL_OUT_DIR=${hexagonSkelStagingDir.get().dir("release").asFile.absolutePath}"
                    }
                }
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // 빌트인 Kotlin: jvmTarget은 compileOptions.targetCompatibility(17)를 따른다
    buildFeatures {
        compose = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

/** 앱 라이선스 화면이 읽는 고지 원문. 저장소 루트 문서를 그대로 복사해 내용이 갈라지지 않게 한다 */
abstract class CopyLicenseNotices : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val sources: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val dir = outputDir.get().asFile
        dir.deleteRecursively()
        dir.mkdirs()
        sources.files.forEach { it.copyTo(File(dir, it.name)) }
    }
}

/** Hexagon SDK가 있는 Linux/Windows 빌드에서 생성된 HTP 스켈레톤(v73..v85)을 APK assets/htp/로 복사한다 */
abstract class CopyHexagonHtpAssets : DefaultTask() {
    @get:Input
    abstract val enabledForBuild: Property<Boolean>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NAME_ONLY)
    abstract val skelFiles: ConfigurableFileCollection

    @get:OutputDirectory
    abstract val outputDir: DirectoryProperty

    @TaskAction
    fun copy() {
        val out = outputDir.get().asFile
        out.deleteRecursively()
        out.mkdirs()
        if (!enabledForBuild.get()) return
        val files = skelFiles.files.filter { it.isFile }
        check(files.isNotEmpty()) { "Hexagon HTP skeleton libraries were not generated in staging dir" }
        val htpOut = File(out, "htp").apply { mkdirs() }
        files.forEach { it.copyTo(File(htpOut, it.name), overwrite = true) }
    }
}

androidComponents {
    onVariants { variant ->
        val cap = variant.name.replaceFirstChar { it.uppercase() }
        val copy = tasks.register<CopyLicenseNotices>("copy${cap}LicenseNotices") {
            sources.from(rootProject.file("THIRD_PARTY_NOTICES.md"), rootProject.file("LICENSE"))
        }
        variant.sources.assets?.addGeneratedSourceDirectory(copy, CopyLicenseNotices::outputDir)

        val copyHtp = tasks.register<CopyHexagonHtpAssets>("copy${cap}HexagonHtpAssets") {
            enabledForBuild.set(hexagonSdkRoot != null)
            if (hexagonSdkRoot != null) {
                skelFiles.from(fileTree(hexagonSkelStagingDir.map { it.dir(variant.name) }) { include("libggml-htp-*.so") })
                dependsOn(tasks.matching { it.name == "externalNativeBuild$cap" })
            }
        }
        variant.sources.assets?.addGeneratedSourceDirectory(copyHtp, CopyHexagonHtpAssets::outputDir)
    }
}

/** 호스트 C++ 컴파일러로 Android/ggml 의존성 없는 네이티브 DSP 헤더(`htdemucs/stft.h`)의 수치 회귀를 검증한다 */
abstract class RunHostNativeTest : DefaultTask() {
    @get:Inject
    abstract val execOperations: ExecOperations

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val headerFiles: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val testSource: RegularFileProperty

    @get:Internal
    abstract val includeDir: DirectoryProperty

    @get:OutputFile
    abstract val resultStamp: RegularFileProperty

    @TaskAction
    fun run() {
        val stamp = resultStamp.get().asFile
        val source = testSource.get().asFile
        val bin = File(stamp.parentFile, source.nameWithoutExtension)
        stamp.parentFile.mkdirs()
        stamp.delete()
        bin.delete()
        execOperations.exec {
            commandLine(
                "c++", "-O2", "-std=c++17", "-Wall", "-Wextra",
                "-I", includeDir.get().asFile.absolutePath,
                source.absolutePath,
                "-lm",
                "-o", bin.absolutePath,
            )
        }
        execOperations.exec {
            commandLine(bin.absolutePath)
        }
        stamp.writeText("PASSED\n")
    }
}

val testDemucsStftNative = tasks.register<RunHostNativeTest>("testDemucsStftNative") {
    headerFiles.from(file("src/main/cpp/htdemucs/stft.h"))
    testSource.set(file("src/test/cpp/htdemucs_stft_test.cpp"))
    includeDir.set(file("src/main/cpp"))
    resultStamp.set(layout.buildDirectory.file("intermediates/host-native-tests/htdemucs_stft_test.passed"))
}

tasks.matching { it.name == "testDebugUnitTest" }.configureEach {
    dependsOn(testDemucsStftNative)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.08.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    // material-icons-extended(AAR 34MB)는 쓰지 않는다 — 필요한 아이콘이 13개뿐이고
    // minifyEnabled=false라 R8이 걷어내지도 못해 전량이 dex에 실린다.
    // core에 없는 글리프(play·pause·music_note·link·forward/replay 5·10)는 res/drawable 벡터를 쓴다.
    implementation("androidx.compose.material:material-icons-core")
    // ui-tooling / ui-tooling-preview는 넣지 않는다 — @Preview가 하나도 없어서 쓰이지 않는데
    // debug APK에 레이아웃 인스펙터용 코드가 실린다. @Preview를 쓰기 시작하면 되살릴 것.

    implementation("androidx.core:core-ktx:1.19.0")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.navigation:navigation-compose:2.10.0")

    val room = "2.8.4"
    implementation("androidx.room:room-runtime:$room")
    ksp("androidx.room:room-compiler:$room")

    implementation("androidx.datastore:datastore-preferences:1.2.1")

    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.29.0")

    implementation("androidx.documentfile:documentfile:1.1.0")

    // 유튜브 링크 → 오디오 스트림 추출 (GPL-3.0 — 배포 시 라이선스 영향, THIRD_PARTY_NOTICES.md 참조)
    // JitPack 태그 빌드: https://jitpack.io/#TeamNewPipe/NewPipeExtractor
    // minifyEnabled=false라 ProGuard keep 규칙(rhino)은 불필요
    implementation("com.github.TeamNewPipe:NewPipeExtractor:v0.26.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}

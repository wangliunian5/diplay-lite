import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val releaseKeystoreEnvSet = !System.getenv("ANDROID_KEYSTORE_PATH").isNullOrBlank()
val releaseKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")
    ?: "${System.getProperty("user.home")}${File.separator}.android${File.separator}debug.keystore"
val releaseKeystoreUsable = releaseKeystorePath.isNotBlank() && File(releaseKeystorePath).exists()

android {
    namespace = "com.shilapi.diplay.lite"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.shilapi.diplay.lite"
        minSdk = 16

        targetSdk = 34

        versionCode = 346
        versionName = "1.7.8-vc346"
    }

    defaultConfig {
        val localProps = Properties().apply {
            val f = rootProject.file("local.properties")
            if (f.exists()) f.inputStream().use { load(it) }
        }
        buildConfigField("String", "GITEE_LOG_TOKEN", "\"${localProps.getProperty("GITEE_LOG_TOKEN") ?: ""}\"")

        buildConfigField("boolean", "WIRED_NCM_GUARD_ENABLED", "false")

        buildConfigField("boolean", "FE6_ROOT_PROBE", "true")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }

    signingConfigs {
        if (releaseKeystoreUsable) {
            create("release") {
                storeFile = file(releaseKeystorePath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD") ?: "android"
                keyAlias = System.getenv("ANDROID_KEY_ALIAS") ?: "androiddebugkey"
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD") ?: "android"
            }
        }
    }

    buildTypes {
        release {

            isMinifyEnabled = false
            isShrinkResources = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (releaseKeystoreUsable) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    lint {
        abortOnError = false

        checkReleaseBuilds = false

        checkDependencies = true

        error += "NewApi"
    }
}

dependencies {

    implementation(project(":shared"))
}

val runtimeIdentityDir = System.getenv("DIPLAY_IDENTITY_DIR")?.takeIf { it.isNotBlank() }
    ?: rootProject.file("../auth/offline-mfi").absolutePath
val runtimeIdentityTarget = file("src/main/assets/offline-mfi")
val runtimeIdentityFiles = listOf("identity.pk8", "certificate.p7b")

tasks.register("injectRuntimeIdentity") {
    group = "build"
    description = "Copy allowed CarPlay identity assets from an external dir into app assets (never committed)"
    val srcDir = File(runtimeIdentityDir)
    val dstDir = runtimeIdentityTarget
    doLast {
        if (!srcDir.isDirectory) {
            logger.warn(
                "未找到 CarPlay 身份资产目录 $srcDir —— 将产出不带身份的 APK（纯源码构建语义）。" +
                    "需打包请把 identity.pk8 与 certificate.p7b 放入该目录，或设置环境变量 DIPLAY_IDENTITY_DIR。"
            )
            return@doLast
        }

        val present = runtimeIdentityFiles.filter {
            File(srcDir, it).let { file -> file.isFile && file.length() > 0 }
        }
        if (present.size != runtimeIdentityFiles.size) {
            throw GradleException(
                "身份资产不完整或为空：$srcDir 中应有 $runtimeIdentityFiles（且非空），实得 $present"
            )
        }
        dstDir.mkdirs()
        present.forEach { name -> File(srcDir, name).copyTo(File(dstDir, name), overwrite = true) }
        logger.lifecycle("已注入 CarPlay 身份资产 $present（来源：$srcDir）")
    }
}

val usbFirmwareDir = System.getenv("DIPLAY_USB_FIRMWARE_DIR")?.takeIf { it.isNotBlank() }
    ?: rootProject.file("../auth/usbbt_fw").absolutePath
val usbFirmwareTarget = file("src/main/assets/usbbt_fw")

tasks.register("injectUsbbtFirmware") {
    group = "build"
    description = "Copy external Realtek/Broadcom USB Bluetooth firmware into app assets (never committed)"
    val srcDir = File(usbFirmwareDir)
    val dstDir = usbFirmwareTarget
    doLast {
        if (!srcDir.isDirectory) {
            logger.warn(
                "未找到 USB 蓝牙固件目录 $srcDir —— 将产出不带固件的 APK（纯源码构建语义）。" +
                    "需支持 Realtek/Broadcom ROM 模式 dongle（如 CM390）请把固件放入该目录，" +
                    "或设置环境变量 DIPLAY_USB_FIRMWARE_DIR（来源见 FIRMWARE.md）。"
            )
            return@doLast
        }

        dstDir.mkdirs()
        srcDir.walkTopDown().filter { it.isFile }.forEach { f ->
            val rel = f.relativeTo(srcDir).path
            File(dstDir, rel).parentFile?.mkdirs()
            f.copyTo(File(dstDir, rel), overwrite = true)
        }
        logger.lifecycle("已注入 USB 蓝牙固件（来源：$srcDir → $dstDir）")
    }
}

val pcmCapDir = System.getenv("DIPLAY_PCMCAP_DIR")?.takeIf { it.isNotBlank() }
    ?: rootProject.file("../auth/tinycap/bin").absolutePath
val pcmCapTarget = file("src/main/assets/tinycap")

tasks.register("injectTinycap") {
    group = "build"
    description = "Copy external diplay-pcmcap binaries (root PCM capture) into app assets (never committed)"
    val srcDir = File(pcmCapDir)
    val dstDir = pcmCapTarget
    doLast {
        if (!srcDir.isDirectory) {
            logger.warn(
                "未找到 PCM 直采二进制目录 $srcDir —— 产出不带 R1 root 直采档的诊断包（layer C R1=SKIP）。" +
                    "需要该能力请先执行 auth/tinycap/build.sh，或设置 DIPLAY_PCMCAP_DIR。"
            )
            return@doLast
        }
        dstDir.mkdirs()
        srcDir.listFiles()?.filter { it.isFile }?.forEach { f ->
            f.copyTo(File(dstDir, f.name), overwrite = true)
        }
        logger.lifecycle("已注入 PCM 直采二进制（来源：$srcDir → $dstDir）")
    }
}

tasks.named("preBuild").configure {
    dependsOn("injectRuntimeIdentity", "injectUsbbtFirmware", "injectTinycap")
}

tasks.register("ciRelease") {
    group = "build"
    description = "Signed release build + archive APK to repo apks/ (vc154 signing-solidified CI task)"
    dependsOn("assembleRelease")
    doLast {
        if (!releaseKeystoreUsable) {
            throw GradleException(
                "ciRelease：缺少签名 keystore，拒绝产出未签名的对外包。\n" +
                    "  现状：ANDROID_KEYSTORE_PATH 未设置，且缺省 ${releaseKeystorePath} 不存在。\n" +
                    "  配置方法：设置 ANDROID_KEYSTORE_PATH / ANDROID_KEYSTORE_PASSWORD / " +
                    "ANDROID_KEY_ALIAS / ANDROID_KEY_PASSWORD 四个环境变量指向正式密钥；" +
                    "开发机也可放一份 SDK debug.keystore 到上述缺省路径。\n" +
                    "  若只是纯源码编译验证（不需要签名），请改用 assembleRelease。"
            )
        }
        if (!releaseKeystoreEnvSet) {
            println(
                "⚠️⚠️⚠️ ciRelease：未设置 ANDROID_KEYSTORE_PATH，本包用 SDK debug key 签名" +
                    "（$releaseKeystorePath）——仅限开发/外测分发，正式发布请配置正式密钥环境变量。 ⚠️⚠️⚠️"
            )
        }
        val versionName = android.defaultConfig.versionName as String
        val versionCode = android.defaultConfig.versionCode
        val output = file("build/outputs/apk/release/app-release.apk")
        if (!output.exists()) {
            throw GradleException("ciRelease：未找到 ${output.absolutePath}（assembleRelease 产物缺失）")
        }
        val archiveDir = System.getenv("DIPLAY_APK_ARCHIVE_DIR")
            ?: rootProject.file("../apks").absolutePath
        val target = File(archiveDir, "DiPlay-$versionName-cluster1-vc$versionCode.apk")
        target.parentFile.mkdirs()
        output.copyTo(target, overwrite = true)
        println("ciRelease：APK 已归档 ${target.absolutePath}")
    }
}

run {
    val checkedName = android.defaultConfig.versionName ?: ""
    val checkedCode = android.defaultConfig.versionCode
    val versionNamePattern = Regex("""^\d\.\d\.\d-vc\d+$""")
    if (!versionNamePattern.matches(checkedName)) {
        throw GradleException(
            "VERSION CHECK FAILED: versionName=\"$checkedName\" does not match a.b.c-vcN.\n" +
                "  expected: each of a/b/c is ONE digit 0-9, then \"-vc<versionCode>\" (e.g. 1.5.1-vc250)\n" +
                "  actual:   versionName=\"$checkedName\", versionCode=$checkedCode\n" +
                "  rule: sync spec section 8 (工程文档/10-同步规范.md §8)"
        )
    }
    val nameCode = checkedName.substringAfter("-vc").toIntOrNull()
    if (nameCode != checkedCode) {
        throw GradleException(
            "VERSION CHECK FAILED: vc in versionName (${nameCode ?: "unparsable"}) != versionCode ($checkedCode).\n" +
                "  expected: versionName ends with \"-vc$checkedCode\"\n" +
                "  actual:   versionName=\"$checkedName\", versionCode=$checkedCode\n" +
                "  rule: sync spec section 8 (工程文档/10-同步规范.md §8)"
        )
    }
}

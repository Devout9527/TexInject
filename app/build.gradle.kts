/*
 * Copyright (C) 2026 Devout9527
 * SPDX-License-Identifier: AGPL-3.0-or-later
 *
 * This file is part of TexInject.
 * TexInject is free software: you can redistribute it and/or modify it under the
 * terms of the GNU Affero General Public License as published by the Free Software
 * Foundation, either version 3 of the License, or (at your option) any later version.
 *
 * TexInject is distributed in the hope that it will be useful, but WITHOUT ANY
 * WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A
 * PARTICULAR PURPOSE. See the GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License along
 * with TexInject. If not, see <https://www.gnu.org/licenses/>.
 */
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "com.kael.texinject"
    compileSdk = 37
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.kael.texinject"
        minSdk = 33
        targetSdk = 36
        versionCode = 160
        versionName = "1.6.0"

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    // assets 里的内置资源包本身就是 zip（.mcpack），再压一遍纯属浪费编译时间和内存；
    // 图片类（png）已是压缩格式，aapt2 压了反而变大。全部按原样打包。
    androidResources {
        noCompress += listOf("mcpack", "zip", "png", "jpg", "jpeg", "ktx", "tga", "astc")
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // 签名密码不写死在源码里：
    //   CI  -> 从 GitHub Secrets 注入环境变量
    //   本地 -> 放在 gitignore 掉的 local.properties
    val localProps = Properties()
    val localPropsFile = rootProject.file("local.properties")
    if (localPropsFile.exists()) {
        localPropsFile.inputStream().use { stream -> localProps.load(stream) }
    }
    fun secret(k: String, d: String): String {
        val e = System.getenv(k)
        if (e != null && e.isNotEmpty()) return e
        val p = localProps.getProperty(k)
        if (p != null && p.isNotEmpty()) return p
        return d
    }

    signingConfigs {
        create("release") {
            storeFile = rootProject.file(secret("KEYSTORE_PATH", "keystore/release.jks"))
            storePassword = secret("KEYSTORE_PASSWORD", "")
            keyAlias = secret("KEY_ALIAS", "texinject")
            keyPassword = secret("KEY_PASSWORD", "")
        }
    }

    buildTypes {
        release {
            // R8：压缩 + 混淆 + 资源裁剪
            isMinifyEnabled = true
            isShrinkResources = true
            // 不签名：本地构建没有 CI Secrets 里的 keystore 密码，签了也用不了。
            // signConfig 留 null → 产出的是 app-release-unsigned.apk。
            // CI 上注入了 secrets 才挂签名（见下方 hasReleasePass 判断）。
            // 注：此判断不影响 apk 内容，只决定要不要在最后一步盖章。
            val hasReleasePass = secret("KEYSTORE_PASSWORD", "").isNotEmpty()
            signingConfig = if (hasReleasePass) {
                signingConfigs.getByName("release")
            } else {
                // 不签名：留空。AGP 会产出 app-release-unsigned.apk，
                // 不能像 debug 那样挂 debug 签名（那会被 LSPosed 当成调试包）。
                null
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    // CI 上 lintVitalRelease 要跑 30+ 秒，且从没拦下过真问题；release 构建直接关掉。
    // 需要检查时本地跑 ./gradlew lint。
    lint {
        checkReleaseBuilds = false
        abortOnError = false
        checkDependencies = false
    }

    // AGP 9 的 Compose Preview 任务要求单元测试可解析 Android 资源
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    buildFeatures {
        compose = true
        // 日志头部要写模块自己版本号。LSPosed 加载的模块不一定是「用户在系统里装的
        // 那个 APK」，createPackageContext 可能拿不到，所以用编译期常量最稳。
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// AGP 9.5 的 generateReleaseComposePreviewRunfiles 会强制要求 release variant
// 也开单元测试（它要借 unit-test 的 resource APK 给 Layoutlib 供 XML 资源），
// 否则连 :app:tasks 都跑不起来。这里显式开启，让预览任务能注册。
// ApplicationVariantBuilder 实现了 HasUnitTestBuilder，用它转一下才拿得到该属性。
androidComponents {
    beforeVariants { variant ->
        (variant as com.android.build.api.variant.HasUnitTestBuilder).enableUnitTest = true
    }
}

dependencies {
    // 现代 LibXposed API 102（compileOnly，运行时由 LSPosed 框架提供）
    compileOnly(files("libs/libxposed-api-102.jar"))

    // Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.savedstate.ktx)
    debugImplementation("androidx.compose.ui:ui-tooling")
}
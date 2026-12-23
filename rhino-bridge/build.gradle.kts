plugins {
    id("com.android.library")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

android {
    namespace = "io.github.rhinobridge"
    compileSdk = 37

    defaultConfig {
        minSdk = 33
        // 只在调试包里使用；规则是为了万一将来被 release 引入时 BaseFunction 子类仍可被引擎调用。
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_25
        targetCompatibility = JavaVersion.VERSION_25
    }
}

dependencies {
    // 源码原样取自 Bxdj99/rhino-java-bridge（MIT，commit 6e4a28b），依赖版本与上游一致。
    implementation(libs.rhino)
    // javaSubclass 需要在运行时生成抽象类的子类（javaProxy 只能代理接口）。
    implementation(libs.dexmaker)
}

import com.xmlcalabash.build.ExternalDependencies

import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinVersion

plugins {
  id("org.jetbrains.kotlin.jvm")
}

val saxonGroup = project.findProperty("saxonGroup")
val saxonArtifact = project.findProperty("saxonArtifact")
val saxonVersion = project.findProperty("saxonVersion")

repositories {
    mavenLocal()
    mavenCentral()
    maven { url = uri("https://repository.jboss.org/nexus/content/repositories/thirdparty-releases/") }
    maven { url = uri("https://maven.saxonica.com/maven") }
}

val distributionClasspath = configurations.create("distributionClasspath") {
  extendsFrom(configurations["runtimeClasspath"])
}

val releaseArtifacts = configurations.consumable("releaseArtifacts")

// Force some versions across all the projects
configurations.all {
  resolutionStrategy.eachDependency {
    if (requested.group == "xml-apis" && requested.name == "xml-apis") {
      useVersion("1.4.01")
    }
    if (requested.group == "org.slf4j" && requested.name == "slf4j-api") {
      useVersion(ExternalDependencies.version("org.slf4j:slf4j-api"))
    }
    if (requested.group == "org.relaxng" && (requested.name == "jing" || requested.name == "trang")) {
      useVersion(ExternalDependencies.version("org.relaxng:jing"))
    }
    if (requested.group == "org.xmlresolver") {
      useVersion(ExternalDependencies.version("org.xmlresolver:xmlresolver"))
    }
    if (requested.group == "net.sourceforge.plantuml") {
      useVersion(ExternalDependencies.version("net.sourceforge.plantuml:plantuml"))
    }
    if (requested.group == "com.nwalsh" && requested.name == "sinclude") {
      useVersion(ExternalDependencies.version("com.nwalsh:sinclude"))
    }
  }
}

dependencies {
  implementation(platform("org.jetbrains.kotlin:kotlin-bom:${ExternalDependencies.version("org.jetbrains.kotlin:kotlin-stdlib")}"))
  implementation("${saxonGroup}:${saxonArtifact}:${saxonVersion}")
  implementation("org.apache.logging.log4j:log4j-api-kotlin:1.4.0")

  distributionClasspath("${saxonGroup}:${saxonArtifact}:${saxonVersion}")

  constraints {
    implementation("net.sf.saxon:Saxon-HE") {
      version {
        strictly ("${saxonVersion}")
      }
    }
  }

  testImplementation("org.junit.jupiter:junit-jupiter:5.10.1")
  testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(27)
        vendor = JvmVendorSpec.ADOPTIUM
    }
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

// The build/test JDK is independent of the minimum JVM supported by consumers.
// Modules with newer dependencies override targetCompatibility below this convention.
val consumerJavaVersion = providers.provider {
    extensions.getByType<JavaPluginExtension>().targetCompatibility.majorVersion
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(consumerJavaVersion.map { it.toInt() })
}

tasks.withType<KotlinCompile>().configureEach {
    compilerOptions {
        languageVersion.set(KotlinVersion.KOTLIN_2_5)
        apiVersion.set(KotlinVersion.KOTLIN_2_5)
        jvmTarget.set(consumerJavaVersion.map { JvmTarget.fromTarget(it) })
        // Also reject references to JDK APIs newer than the consumer's Java version.
        freeCompilerArgs.add(consumerJavaVersion.map { "-Xjdk-release=${it}" })
    }
}

tasks.withType<JavaExec>().configureEach {
    javaLauncher.set(javaToolchains.launcherFor(java.toolchain))
}

tasks.named<Test>("test") {
    useJUnitPlatform()
    testLogging {
        events("passed", "skipped", "failed", "standardOut", "standardError")
    }
}

artifacts {
  add(releaseArtifacts.name, tasks.named("jar"))
}

import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins { id("org.jetbrains.kotlin.jvm") }

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

val live: SourceSet by sourceSets.creating {
    compileClasspath += sourceSets.main.get().output
    runtimeClasspath += sourceSets.main.get().output
}
configurations["liveImplementation"].extendsFrom(configurations["implementation"])

dependencies {
    testImplementation(kotlin("test-junit"))
    testImplementation("junit:junit:4.13.2")
}

// The engine against the real WARP: ./gradlew :engine:live -Pcores=<dir with the built programs>
tasks.register<JavaExec>("live") {
    classpath = live.runtimeClasspath
    mainClass.set("LiveKt")
    providers.gradleProperty("servers").orNull?.let { systemProperty("servers", it) }
    args(listOf(providers.gradleProperty("cores").getOrElse("../app/src/main/jniLibs/x86_64")) + listOfNotNull(providers.gradleProperty("mode").orNull))
}

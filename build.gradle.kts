plugins {
    kotlin("jvm") version "2.1.20"
    application
}
repositories { mavenCentral() }
dependencies {
    implementation("com.github.ben-manes.caffeine:caffeine:3.2.2")
    testImplementation(kotlin("test"))
    implementation("com.zaxxer:HikariCP:6.3.0")
    runtimeOnly("org.slf4j:slf4j-simple:2.0.17")
    implementation("org.postgresql:postgresql:42.7.7")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.18.6")
}
kotlin { jvmToolchain(21) }
application { mainClass.set("tickerping.MainKt") }

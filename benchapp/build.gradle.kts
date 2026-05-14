// embed-bench — Spring Boot 3 + JDK 21 + Loom virtual threads + oracledb 23
plugins {
    id("org.springframework.boot") version "3.3.4"
    id("io.spring.dependency-management") version "1.1.6"
    java
    application
}

group = "bench"
version = "0.1.0"

java {
    toolchain { languageVersion.set(JavaLanguageVersion.of(21)) }
}

repositories { mavenCentral() }

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-webflux") // WebClient
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")
    implementation("com.oracle.database.jdbc:ojdbc11:23.5.0.24.07")
    implementation("com.oracle.database.jdbc:ucp11:23.5.0.24.07")
}

application {
    mainClass.set("bench.BenchApp")
    applicationDefaultJvmArgs = listOf(
        "-Xms2g", "-Xmx4g",
        "--enable-preview"
    )
}

tasks.withType<JavaCompile> { options.compilerArgs.add("--enable-preview") }
tasks.withType<JavaExec> { jvmArgs("--enable-preview") }

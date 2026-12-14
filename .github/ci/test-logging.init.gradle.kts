allprojects {
    tasks.withType(org.gradle.api.tasks.testing.Test::class.java).configureEach {
        testLogging {
            exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
            showStackTraces = true
            showCauses = true
        }
    }
}

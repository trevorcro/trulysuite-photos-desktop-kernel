allprojects {
    repositories {
        google()
        mavenCentral()
    }
}

val newBuildDir: Directory =
    rootProject.layout.buildDirectory
        .dir("../../build")
        .get()
rootProject.layout.buildDirectory.value(newBuildDir)

subprojects {
    val newSubprojectBuildDir: Directory = newBuildDir.dir(project.name)
    project.layout.buildDirectory.value(newSubprojectBuildDir)
}
// tflite_flutter (the Camera's sensitive-photo check) compiles its Java for
// 11 and, under the app's Kotlin, its Kotlin for 17, which Gradle refuses:
// its Java goes to 17 too (as in All In One, client/android).
subprojects {
    if (name == "tflite_flutter") {
        afterEvaluate {
            val android = extensions.findByName("android") ?: return@afterEvaluate
            val options = android.javaClass.getMethod("getCompileOptions").invoke(android)
            for (setter in listOf("setSourceCompatibility", "setTargetCompatibility")) {
                options.javaClass.getMethod(setter, JavaVersion::class.java)
                    .invoke(options, JavaVersion.VERSION_17)
            }
        }
    }
}
subprojects {
    project.evaluationDependsOn(":app")
}

tasks.register<Delete>("clean") {
    delete(rootProject.layout.buildDirectory)
}

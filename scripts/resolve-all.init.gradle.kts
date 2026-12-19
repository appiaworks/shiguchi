// Init script for regenerating gradle/verification-metadata.xml (see CONTRIBUTING.md,
// "Dependency verification"). Resolves every resolvable configuration of every project, so
// test, tool and plugin classpaths are checksummed too, not only what `build` happens to touch.
//
//   ./gradlew -I scripts/resolve-all.init.gradle.kts --write-verification-metadata sha256 resolveAll build -x test
allprojects {
    tasks.register("resolveAll") {
        notCompatibleWithConfigurationCache("resolves configurations")
        doLast {
            configurations.filter { it.isCanBeResolved }.forEach {
                try {
                    it.resolve()
                } catch (e: Exception) {
                    println("skip ${project.path}:${it.name}: ${e.message?.lines()?.first()}")
                }
            }
        }
    }
}

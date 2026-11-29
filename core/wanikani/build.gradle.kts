// WaniKani: a read-only client for API v2, incremental sync into an offline cache, and the
// dashboard figures. Nothing here ever submits reviews or changes WaniKani's schedule.
dependencies {
    "api"(project(":core:study"))
    "implementation"(libs.kotlinx.serialization.json)
    "implementation"(libs.kotlinx.coroutines.core)
}

dependencies {
    "testImplementation"(libs.kotlinx.coroutines.test)
}

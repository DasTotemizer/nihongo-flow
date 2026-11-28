package app.nihongoflow.core.wanikani

import kotlinx.datetime.Instant

enum class SubjectType(val apiName: String) {
    RADICAL("radical"), KANJI("kanji"), VOCABULARY("vocabulary"), KANA_VOCABULARY("kana_vocabulary");

    companion object {
        fun of(name: String): SubjectType? = entries.firstOrNull { it.apiName == name }
    }
}

/** A WaniKani radical, kanji or vocabulary item, with only what Nihongo Flow shows. */
data class WkSubject(
    val id: Long,
    val type: SubjectType,
    val level: Int,
    /** Null for radicals that are only an image. */
    val characters: String?,
    /** Primary meaning first. */
    val meanings: List<String>,
    /** Primary reading first. Empty for radicals. */
    val readings: List<String>,
)

/** The learner's progress on one subject, as WaniKani schedules it. Read only. */
data class WkAssignment(
    val id: Long,
    val subjectId: Long,
    val srsStage: Int,
    val availableAt: Instant?,
    val startedAt: Instant?,
    val burnedAt: Instant?,
    val hidden: Boolean,
) {
    val group: SrsGroup get() = SrsGroup.ofStage(srsStage, startedAt != null)
}

data class WkUser(val username: String, val level: Int, val maxLevelGranted: Int)

/** WaniKani's SRS stages as the site names them. */
enum class SrsGroup(val label: String) {
    LESSON("In lessons"), APPRENTICE("Apprentice"), GURU("Guru"), MASTER("Master"), ENLIGHTENED("Enlightened"), BURNED("Burned");

    companion object {
        fun ofStage(stage: Int, started: Boolean): SrsGroup = when {
            !started || stage == 0 -> LESSON
            stage <= 4 -> APPRENTICE
            stage <= 6 -> GURU
            stage == 7 -> MASTER
            stage == 8 -> ENLIGHTENED
            else -> BURNED
        }
    }
}

/** Why a WaniKani request didn't work, in terms the app can explain. */
sealed class WaniKaniException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** The token is wrong, or was deleted or revoked on WaniKani. */
    class TokenRejected : WaniKaniException("WaniKani didn't accept this token. It may be mistyped, or it was deleted on WaniKani.")
    class Offline(cause: Throwable) : WaniKaniException("Couldn't reach WaniKani. Check your connection and try again.", cause)
    class RateLimited : WaniKaniException("WaniKani asked to slow down. Try again in a minute.")
    class Server(val code: Int) : WaniKaniException("WaniKani had a problem (error $code). Try again later.")
    class BadResponse(cause: Throwable) : WaniKaniException("WaniKani sent something unexpected.", cause)
}

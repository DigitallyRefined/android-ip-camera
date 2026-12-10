package com.github.digitallyrefined.androidipcamera.helpers

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit
import androidx.preference.PreferenceManager
import org.json.JSONObject
import java.util.Locale

/** Object/audio classes that a recording event can match. */
enum class RecordingEventCategory(val tag: String) {
    PERSON("person"),
    VEHICLE("vehicle"),
    ANIMAL("animal"),
}

/**
 * Which video/audio events should start a recording in "Record on event" mode.
 *
 * The event types are shared by both sources: checking Video makes them trigger on video events,
 * checking Audio makes them trigger on sound events, and checking both applies them to both.
 *
 * Invariants: at least one source and at least one event type stay selected. The web UI also
 * prevents clearing the last checked item.
 */
data class RecordingEventConfig(
    val video: Boolean = true,
    val audio: Boolean = false,
    val any: Boolean = true,
    val person: Boolean = false,
    val vehicle: Boolean = false,
    val animal: Boolean = false,
) {
    fun normalized(): RecordingEventConfig {
        var next = this
        if (!next.video && !next.audio) next = next.copy(video = true)
        if (!next.hasType()) next = next.copy(any = true)
        return next
    }

    fun hasType(): Boolean = any || person || vehicle || animal

    fun categorySelected(category: RecordingEventCategory): Boolean = when (category) {
        RecordingEventCategory.PERSON -> person
        RecordingEventCategory.VEHICLE -> vehicle
        RecordingEventCategory.ANIMAL -> animal
    }

    fun categories(): Set<RecordingEventCategory> = buildSet {
        if (person) add(RecordingEventCategory.PERSON)
        if (vehicle) add(RecordingEventCategory.VEHICLE)
        if (animal) add(RecordingEventCategory.ANIMAL)
    }

    /** True when specific video classes must be classified for recording. */
    fun needsObjectDetection(): Boolean = video && categories().isNotEmpty()

    /** True when audio classification is needed to tell events apart. */
    fun needsSoundClassification(): Boolean = audio && categories().isNotEmpty()

    fun toJsonObject(): JSONObject = JSONObject().apply {
        put("video", video)
        put("audio", audio)
        put("any", any)
        put("person", person)
        put("vehicle", vehicle)
        put("animal", animal)
    }

    override fun toString(): String = toJsonObject().toString()

    companion object {
        const val PREF = "recording_events"

        val DEFAULT = RecordingEventConfig()

        fun read(prefs: SharedPreferences): RecordingEventConfig =
            parse(prefs.getString(PREF, null))

        fun read(context: Context): RecordingEventConfig = read(prefs(context))

        fun write(prefs: SharedPreferences, config: RecordingEventConfig) {
            prefs.edit { putString(PREF, config.normalized().toJsonObject().toString()) }
        }

        fun parse(raw: String?): RecordingEventConfig {
            if (raw.isNullOrBlank()) return DEFAULT
            return try {
                val json = JSONObject(raw)
                RecordingEventConfig(
                    video = json.optBoolean("video", DEFAULT.video),
                    audio = json.optBoolean("audio", DEFAULT.audio),
                    any = json.optBoolean("any", DEFAULT.any),
                    person = json.optBoolean("person", DEFAULT.person),
                    vehicle = json.optBoolean("vehicle", DEFAULT.vehicle),
                    animal = json.optBoolean("animal", DEFAULT.animal),
                ).normalized()
            } catch (_: Exception) {
                DEFAULT
            }
        }

        private fun prefs(context: Context): SharedPreferences =
            PreferenceManager.getDefaultSharedPreferences(context)
    }
}

/** Maps YAMNet labels to the coarse person/vehicle/animal event categories. */
object SoundEventClassPolicy {
    private val PERSON_LABELS = setOf(
        "speech", "child speech, kid speaking", "conversation", "narration, monologue",
        "babbling", "speech synthesizer", "shout", "bellow", "whoop", "yell",
        "children shouting", "screaming", "whispering", "laughter", "baby laughter",
        "giggle", "snicker", "belly laugh", "chuckle, chortle", "crying, sobbing",
        "baby cry, infant cry", "whimper", "wail, moan", "sigh", "singing", "choir",
        "yodeling", "chant", "mantra", "child singing", "synthetic singing", "rapping",
        "humming", "groan", "grunt", "whistling", "breathing", "wheeze", "cough",
        "throat clearing", "sneeze", "sniff", "cheering", "applause", "chatter",
        "crowd", "hubbub, speech noise, speech babble", "children playing",
    )
    private val VEHICLE_LABELS = setOf(
        "vehicle", "motor vehicle (road)", "car", "vehicle horn, car horn, honking",
        "car alarm", "skidding", "tire squeal", "car passing by", "race car, auto racing",
        "truck", "air brake", "air horn, truck horn", "reversing beeps",
        "ice cream truck, ice cream van", "bus", "emergency vehicle",
        "police car (siren)", "ambulance (siren)", "fire engine, fire truck (siren)",
        "motorcycle", "traffic noise, roadway noise", "bicycle", "engine", "idling",
        "accelerating, revving, vroom", "engine starting", "engine knocking",
        "light engine (high frequency)", "medium engine (mid frequency)",
        "heavy engine (low frequency)",
    )
    private val ANIMAL_LABELS = setOf(
        "animal", "domestic animals, pets", "dog", "bark", "yip", "howl", "bow-wow",
        "growling", "whimper (dog)", "cat", "purr", "meow", "hiss", "caterwaul",
        "livestock, farm animals, working animals", "horse", "clip-clop", "neigh, whinny",
        "cattle, bovinae", "moo", "cowbell", "pig", "oink", "goat", "bleat", "sheep",
        "fowl", "chicken, rooster", "cluck", "crowing, cock-a-doodle-doo", "turkey",
        "gobble", "duck", "quack", "goose", "honk", "wild animals",
        "roaring cats (lions, tigers)", "roar", "bird", "bird vocalization, bird call, bird song",
        "chirp, tweet", "squawk", "pigeon, dove", "coo", "crow", "caw", "owl", "hoot",
        "bird flight, flapping wings", "canidae, dogs, wolves", "rodents, rats, mice",
        "mouse", "patter", "insect", "cricket",
    )

    fun categoryFor(label: String?): RecordingEventCategory? {
        val key = label?.trim()?.lowercase(Locale.US) ?: return null
        return when {
            key in PERSON_LABELS -> RecordingEventCategory.PERSON
            key in VEHICLE_LABELS -> RecordingEventCategory.VEHICLE
            key in ANIMAL_LABELS -> RecordingEventCategory.ANIMAL
            else -> null
        }
    }
}

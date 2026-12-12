package delivery

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder

@Serializable(with = IncidentSubjectSerializer::class)
sealed interface IncidentSubject {
    val key: String

    val ownerOnly: Boolean

    // Each incident reads the same way: a title naming the thing, then what's wrong, whether it
    // matters, what to do and how the issue closes.
    val title: String
        get() =
            when (this) {
                RedStreak -> "TestFlight verification needs attention"
                is BetaCommit -> "Commit ${sha.take(12)} isn't in TestFlight"
                is AppStoreVersion -> "App Store version $version needs attention"
                is ReviewSubmission -> "App Store review submission $id needs attention"
                is Credential -> "The $secret secret isn't working"
                is Hold -> "Release hold #$issue needs attention"
                is Receipt -> "TestFlight build $version ($number) has no delivery record"
                Audit -> "A delivery record doesn't match its build"
                AppStore -> "App Store Connect couldn't be read"
                Incidents -> "Delivery issues couldn't be updated"
                is Unknown -> "iOS delivery needs attention: $key"
            }

    // What's wrong, in a sentence, when a finding names only its outcome.
    fun problem(outcome: String): String =
        when (this) {
            is BetaCommit ->
                if (outcome == "not delivered")
                    "Commit ${sha.take(12)} is the newest on the delivery branch but isn't in TestFlight."
                else "Commit ${sha.take(12)} isn't in TestFlight: $outcome."
            else ->
                outcome
                    .replaceFirstChar { it.uppercase() }
                    .let {
                        if (it.endsWith('.')) it else "$it."
                    }
        }

    val impact: String
        get() =
            when (this) {
                is BetaCommit -> "Yes. Testers don't have this commit's changes."
                is Receipt ->
                    "Testers aren't affected. Without the record, nothing can tell which code this build came from, so it can't be promoted to the App Store."
                Audit ->
                    "Yes. A record points at the wrong code, so promoting its build to the App Store isn't safe."
                is Credential -> "Yes. Package and Deploy internal fail until the secret works."
                is AppStoreVersion,
                is ReviewSubmission,
                is Hold,
                AppStore ->
                    "App Store releases wait until this is resolved. TestFlight isn't affected."
                Incidents -> "Other delivery issues may be out of date until this is fixed."
                RedStreak,
                is Unknown -> "Check the linked run to judge."
            }

    val action: String
        get() =
            when (this) {
                is BetaCommit -> "Rerun the Common Workflow for this commit, or push a newer one."
                is Receipt ->
                    "Fix what the message above names, then run **Reconcile deliveries** again."
                Audit ->
                    "Check that the receipt tag named above points at the commit its build came from, fix or delete a hand-made tag, then run **Reconcile deliveries** with `audit`."
                is Credential ->
                    "Replace `$secret` in the `ios-delivery` environment. `docs/credentials.md` says where it comes from."
                is AppStoreVersion,
                is ReviewSubmission,
                is Hold ->
                    "Open this version in App Store Connect and resolve the state named above."
                AppStore ->
                    "Check the App Store Connect key and Apple's system status, then run **Reconcile deliveries** again."
                Incidents ->
                    "Check that the workflow token can write issues, then run **Reconcile deliveries** again."
                RedStreak,
                is Unknown -> "Open the linked run."
            }

    val closes: String
        get() =
            when (this) {
                is BetaCommit -> "When this commit or a newer one reaches TestFlight."
                is Receipt ->
                    "When the build gets its receipt tag, TestFlight no longer has it, or `baseline` moves past it."
                Audit -> "When an audit finds every record matches its build."
                is Credential -> "When a run uses the secret successfully."
                is AppStoreVersion,
                is ReviewSubmission,
                is Hold,
                AppStore ->
                    "When Reconcile deliveries reads App Store state and finds nothing to do."
                Incidents -> "When Reconcile deliveries updates its issues without an error."
                RedStreak,
                is Unknown -> "When Reconcile deliveries finds nothing to do."
            }

    data object RedStreak : IncidentSubject {
        override val ownerOnly = false
        override val key = "red-streak"
    }

    data class BetaCommit(val sha: String) : IncidentSubject {
        override val ownerOnly = false

        override val key
            get() = "internal/$sha"
    }

    data class AppStoreVersion(val version: String) : IncidentSubject {
        override val ownerOnly = true

        override val key
            get() = "appstore/$version"
    }

    data class ReviewSubmission(val id: String) : IncidentSubject {
        override val ownerOnly = true

        override val key
            get() = "appstore/review-submission-$id"
    }

    data class Credential(val secret: String) : IncidentSubject {
        override val ownerOnly = true
        override val key
            get() = "credential/$secret"
    }

    data class Hold(val issue: String) : IncidentSubject {
        override val ownerOnly = true

        constructor(issue: Int) : this(issue.toString())

        override val key
            get() = "hold/$issue"
    }

    data class Receipt(val version: String, val number: String) : IncidentSubject {
        override val ownerOnly = true

        override val key
            get() = "receipt/$version/$number"
    }

    data object Audit : IncidentSubject {
        override val ownerOnly = true

        override val key = "audit"
    }

    data object AppStore : IncidentSubject {
        override val ownerOnly = true

        override val key = "appstore"
    }

    data object Incidents : IncidentSubject {
        override val ownerOnly = true

        override val key = "incidents"
    }

    // Preserve unrecognised historical markers instead of reinterpreting or dropping them.
    data class Unknown(override val key: String) : IncidentSubject {
        override val ownerOnly = false
    }

    companion object {
        // Decode legacy keys only at the issue-marker/serialization boundary. Domain decisions
        // use the sealed subject, never string prefixes.
        fun fromKey(key: String): IncidentSubject {
            val match = Regex("(internal|appstore|hold|receipt|credential)/(.*)").matchEntire(key)
            if (match == null)
                return when (key) {
                    "red-streak" -> RedStreak
                    "audit" -> Audit
                    "appstore" -> AppStore
                    "incidents" -> Incidents
                    else -> Unknown(key)
                }
            val value = match.groupValues[2]
            return when (match.groupValues[1]) {
                "internal" -> BetaCommit(value)
                "appstore" -> {
                    val review = Regex("review-submission-(.*)").matchEntire(value)
                    if (review == null) AppStoreVersion(value)
                    else ReviewSubmission(review.groupValues[1])
                }
                "credential" -> Credential(value)
                "hold" -> Hold(value)
                "receipt" -> {
                    val parts = value.split('/')
                    if (parts.size == 2) Receipt(parts[0], parts[1]) else Unknown(key)
                }
                else -> Unknown(key)
            }
        }
    }
}

object IncidentSubjectSerializer : KSerializer<IncidentSubject> {
    override val descriptor =
        PrimitiveSerialDescriptor("delivery.IncidentSubject", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: IncidentSubject) =
        encoder.encodeString(value.key)

    override fun deserialize(decoder: Decoder): IncidentSubject =
        IncidentSubject.fromKey(decoder.decodeString())
}

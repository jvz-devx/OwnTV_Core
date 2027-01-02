package tv.own.owntv.core.parser

import tv.own.owntv.core.database.entity.programmeContentHash
import tv.own.owntv.core.util.TextHash

/**
 * One programme of a guide, valid while the callback that gets it runs: the next one is read into the same
 * object. Most programmes of a sync are stored already, so they are compared by [titleHash] and [contentHash],
 * and the texts are only made for who asks.
 */
abstract class XmltvProgramme {
    /** The channel's id, trimmed and in lower case, as the guide stores it. */
    abstract val channelKey: String
    abstract val startMs: Long
    abstract val stopMs: Long
    abstract val title: String
    abstract val description: String?
    abstract val details: EpgDetails

    /** [TextHash] of [title]. */
    abstract val titleHash: Long

    /** [programmeContentHash] of this programme. */
    abstract val contentHash: Int
}

/** A programme whose texts are there already. */
internal class TextProgramme(
    override val channelKey: String,
    override val startMs: Long,
    override val stopMs: Long,
    override val title: String,
    override val description: String?,
    override val details: EpgDetails,
) : XmltvProgramme() {
    override val titleHash: Long get() = TextHash.of(title)
    override val contentHash: Int get() = programmeContentHash(title.hashCode(), description.hashCode(), stopMs, details)
}

package tv.own.owntv.core.parser

/** Collects one programme's optional details; each field keeps the first value the feed gives. */
internal class XmltvDetailReader {
    private var categories: ArrayList<String>? = null
    private var year: Int? = null
    private var rating: String? = null
    private var ratingSystem: String? = null
    var inRating = false
    private var lengthMin: Int? = null
    private var episode: String? = null

    /**
     * An element [name] inside the programme. [attribute] gives the value of one of its attributes and [text] its text;
     * that is only asked when it is needed, as a pull parser has to move on for it.
     */
    inline fun start(name: String, attribute: (String) -> String?, text: () -> String) {
        when (name) {
            "category" -> {
                val list = categories ?: ArrayList<String>(2).also { categories = it }
                if (list.size < EpgDetails.MAX_CATEGORIES * 2) list.add(text())
            }
            "date" -> if (year == null) year = XmltvDetailRules.year(text())
            "rating" -> if (rating == null) {
                inRating = true
                ratingSystem = attribute("system")
            }
            // <value> also sits inside <star-rating>; only the age rating's is wanted.
            "value" -> if (inRating && rating == null) rating = XmltvDetailRules.rating(ratingSystem, text())
            "length" -> if (lengthMin == null) {
                val units = attribute("units")
                lengthMin = XmltvDetailRules.lengthMinutes(text(), units)
            }
            "episode-num" -> {
                val system = attribute("system")
                val parsed = XmltvDetailRules.episode(system, text())
                // xmltv_ns is normalised ("S1 E3"), so it wins over a broadcaster's own form.
                if (parsed != null && (episode == null || system.equals("xmltv_ns", true))) episode = parsed
            }
        }
    }

    fun result(): EpgDetails =
        if (categories == null && year == null && rating == null && lengthMin == null && episode == null) {
            EpgDetails.NONE
        } else {
            EpgDetails(categories?.let(XmltvDetailRules::categories), year, rating, lengthMin, episode)
        }

    companion object {
        /** The elements that say something about a programme's details. */
        val ELEMENTS = listOf("category", "date", "rating", "length", "episode-num")

        /** Those of them that hold text, and the one a rating holds it in. */
        val WITH_TEXT = setOf("category", "date", "value", "length", "episode-num")
    }
}

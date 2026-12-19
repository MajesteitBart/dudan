package nl.bartvandermeeren.dudan.desktop.live

internal data class ResearchItem(
    val title: String,
    val url: String,
    val evidence: String,
    val imageUrl: String = "",
    val creditUrl: String = "",
    val years: String = "",
    val engines: List<String> = emptyList(),
    val position: Int? = null,
    val family: String = "",
)

internal fun interface ResearchHttp {
    suspend fun get(url: String): String
}

internal data class ResearchPanel(
    val title: String,
    val source: String,
    val items: List<ResearchCard>,
    val busy: Boolean,
    val message: String,
    val pageUrl: String,
    val paused: Boolean = false,
)

internal data class ResearchCard(
    val title: String,
    val description: String,
    val url: String,
    val imageUrl: String = "",
    val creditUrl: String = "",
    val years: String = "",
    val engines: List<String> = emptyList(),
)

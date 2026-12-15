package nl.bartvandermeeren.dudan.data

/** Clark's Dudan endpoint can return the model's worker reports as ordinary user rows. */
internal object WorkerReports {
    private val header = Regex(
        """^\[Background worker (?:batch bat_[0-9a-f]+ finished: |wrk_[0-9a-f]+(?: \([^)\n]+\))? (?:finished\. Objective:|did not finish \())"""
    )

    fun isReport(row: HermesMessage): Boolean {
        if (row.role != "user") return false
        val text = row.content.contentText().trimStart()
        return header.containsMatchIn(text) &&
            text.contains("\nThis is an internal worker-completion event, not a message from ")
    }

    // The preview may end before the internal instruction.
    fun isReportPreview(text: String): Boolean = header.containsMatchIn(text.trimStart())
}

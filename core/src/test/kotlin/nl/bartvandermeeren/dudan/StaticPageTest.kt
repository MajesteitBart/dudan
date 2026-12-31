package nl.bartvandermeeren.dudan

import nl.bartvandermeeren.dudan.data.StaticPage
import org.junit.Assert.assertTrue
import org.junit.Test

class StaticPageTest {
    @Test fun leadingCommentsNeverComeBeforeThePolicy() {
        val page = "<!-- comment -->".repeat(10_000) + "<body>Hello"
        val out = StaticPage.of(page.toByteArray())
        assertTrue(out.startsWith("<!doctype html><meta http-equiv=\"Content-Security-Policy\""))
        assertTrue(out.endsWith(page))
    }

    @Test fun thePolicyComesBeforeAnythingThePageSays() {
        for (page in listOf("<!DOCTYPE html>\n<html><head><script>x</script>", "<!-- hi -->\n<!doctype html><body>", "<body>no doctype</body>", "", "<script>x</script><!doctype html>")) {
            val out = StaticPage.of(page.toByteArray())
            val policy = out.indexOf("Content-Security-Policy")
            assertTrue(page, policy >= 0 && "default-src 'none'" in out && "script-src" !in out)
            assertTrue(page, listOf("<script", "<body", "<html").mapNotNull { tag -> out.indexOf(tag).takeIf { it >= 0 } }.all { it > policy })
        }
    }
}

package io.github.ravivarmachaluvadi.reviewbuddy.hints

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * The team's review guide (`REVIEW_GUIDE.md` or `.reviewbuddy/guide.md`) read as a checklist: every Markdown list item is
 * one point to tick, grouped under the heading above it. Everything else in the file is left out.
 */
class ReviewGuideTest {

    @get:Rule
    val temp = TemporaryFolder()

    /** A heading with no list items under it (the title) is no group of its own. */
    @Test
    fun headingsGroupTheListItems() {
        val guide = parse(
            """
            # Review guide

            Tick each point once you've checked it.

            ## Every change
            - The pull request says why
            - New behaviour has a test

            ## Database
            - Migrations only add columns
            """,
        )
        assertEquals(
            """
            ## Every change
            - The pull request says why  {Every change › The pull request says why}
            - New behaviour has a test  {Every change › New behaviour has a test}
            ## Database
            - Migrations only add columns  {Database › Migrations only add columns}
            """.trimIndent(),
            outline(guide),
        )
    }

    /** `[x]` in the file isn't a tick: ticks are the reviewer's, per branch. An item with no text is left out. */
    @Test
    fun everyListStyleIsAnItemAndTheFilesOwnTicksAreIgnored() {
        val guide = parse(
            """
            ## Checks
            - [ ] dash with a box
            - [x] dash, ticked in the file
            * [X] star
            + plus
            1. numbered
            2) numbered with a bracket
            - [ ]
            -
            """,
        )
        assertEquals(
            listOf("dash with a box", "dash, ticked in the file", "star", "plus", "numbered", "numbered with a bracket"),
            guide.items.map { it.text },
        )
    }

    @Test
    fun nestedItemsSitUnderTheirParent() {
        val guide = parse(
            """
            ## Security
            - Inputs are validated
              - path variables
                - ids are numbers
              - request bodies
            - Secrets stay out of logs
            ${"\t"}- a tab-indented child
            """,
        )
        assertEquals(
            """
            ## Security
            - Inputs are validated  {Security › Inputs are validated}
              - path variables  {Security › Inputs are validated › path variables}
                - ids are numbers  {Security › Inputs are validated › path variables › ids are numbers}
              - request bodies  {Security › Inputs are validated › request bodies}
            - Secrets stay out of logs  {Security › Secrets stay out of logs}
              - a tab-indented child  {Security › Secrets stay out of logs › a tab-indented child}
            """.trimIndent(),
            outline(guide),
        )
        assertEquals("items lists children too, in file order", 6, guide.items.size)
    }

    @Test
    fun codeBlocksCommentsTablesAndParagraphsAreLeftOut() {
        val guide = parse(
            """
            ## Checks
            Some advice, not a point to tick.

            ```yaml
            - not: an item
            ```
            ~~~
            - not an item either
            ~~~
            <!--
            - hidden
            -->
            <!-- - hidden on one line -->
            | Rule | Why |
            |---|---|
            ---
            - the only item
            """,
        )
        assertEquals(listOf("the only item"), guide.items.map { it.text })
    }

    /** Shown in a tree, so Markdown's markup is dropped; a line wrapped under an item is part of it. */
    @Test
    fun inlineMarkupIsShownAsPlainTextAndWrappedLinesJoinTheItem() {
        val guide = parse(
            """
            ## Checks
            - **Bold** and __strong__, *em* and `code`
            - See [the wiki](https://example.invalid/wiki) first
            - A long point that the author
              wrapped onto a second line
            """,
        )
        assertEquals(
            listOf("Bold and strong, em and code", "See the wiki first", "A long point that the author wrapped onto a second line"),
            guide.items.map { it.text },
        )
    }

    /** Each item keeps its own tick: the same words under two headings, or twice under one, are different items. */
    @Test
    fun theSameTextTwiceHasTwoKeys() {
        val guide = parse(
            """
            - Read the diff
            ## API
            - Has a test
            ## Database
            - Has a test
            - Has a test
            """,
        )
        assertEquals(
            listOf("Read the diff", "API › Has a test", "Database › Has a test", "Database › Has a test #2"),
            guide.items.map { it.key },
        )
        assertNull("items before the first heading have no heading", guide.sections.first().heading)
    }

    /** Files saved on Windows end their lines with \r\n. */
    @Test
    fun windowsLineEndings() {
        val guide = ReviewGuides.parse("REVIEW_GUIDE.md", "## Checks\r\n- one\r\n- two\r\n")
        assertEquals(listOf("Checks › one", "Checks › two"), guide.items.map { it.key })
    }

    @Test
    fun findLooksAtTheRepositoryRootThenTheReviewBuddyFolder() {
        val root = temp.newFolder("repo")
        assertNull("no guide", ReviewGuides.find(root.toPath()))

        File(root, ".reviewbuddy").mkdirs()
        File(root, ".reviewbuddy/guide.md").writeText("- from the folder\n")
        assertEquals(".reviewbuddy/guide.md", ReviewGuides.find(root.toPath())?.path)
        assertEquals(listOf("from the folder"), ReviewGuides.find(root.toPath())?.items?.map { it.text })

        File(root, "REVIEW_GUIDE.md").writeText("- from the root\n")
        assertEquals("REVIEW_GUIDE.md", ReviewGuides.find(root.toPath())?.path)
        assertEquals(listOf("from the root"), ReviewGuides.find(root.toPath())?.items?.map { it.text })
    }

    /** A guide with no list in it is still found, so the tab can say there is nothing to tick rather than "no guide". */
    @Test
    fun aGuideWithoutListItemsIsFoundButEmpty() {
        val root = temp.newFolder("repo")
        File(root, "REVIEW_GUIDE.md").writeText("# Review guide\n\nBe kind.\n")
        val guide = ReviewGuides.find(root.toPath())
        assertEquals("REVIEW_GUIDE.md", guide?.path)
        assertEquals(emptyList<GuideItem>(), guide?.items)
    }

    private fun parse(text: String) = ReviewGuides.parse("REVIEW_GUIDE.md", text.trimIndent())

    /** "## heading", then "- text  {key}" indented two spaces per level. */
    private fun outline(guide: ReviewGuide): String {
        val out = ArrayList<String>()
        fun visit(item: GuideItem, depth: Int) {
            out += "  ".repeat(depth) + "- ${item.text}  {${item.key}}"
            item.children.forEach { visit(it, depth + 1) }
        }
        guide.sections.forEach { section ->
            section.heading?.let { out += "## $it" }
            section.items.forEach { visit(it, 0) }
        }
        return out.joinToString("\n")
    }
}

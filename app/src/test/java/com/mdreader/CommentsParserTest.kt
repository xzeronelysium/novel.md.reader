package com.mdreader

import com.mdreader.data.comments.AsuraComments
import com.mdreader.data.comments.CommentImage
import com.mdreader.data.comments.FwnComments
import com.mdreader.data.comics.BatCaveParser
import okhttp3.MultipartBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Comment parsers against the shapes the three live sites actually serve. */
class CommentsParserTest {

    @Test
    fun `asura comments read the api payload with nested replies`() {
        val json = """
            {"success":true,"data":[{
              "id":874367,"content":"Hello & welcome","created_at":"2025-07-17T17:32:48Z",
              "upvotes":920,"downvotes":4,"media_urls":["https://cdn.example/a.webp"],
              "user":{"id":367745,"username":"EdMi",
                      "profile_picture_url":"https://cdn.asurascans.com/profiles/367745.webp"},
              "replies":[{
                "id":99,"content":"reply text","created_at":"2025-07-18T10:00:00Z",
                "upvotes":5,"downvotes":0,"media_urls":[],
                "user":{"id":7,"username":"replier","profile_picture_url":""}
              }]
            }],"meta":{}}
        """.trimIndent()

        val page = AsuraComments.parseList(json, now = 1753000000000L)

        assertEquals(1, page.entries.size)
        val entry = page.entries[0]
        assertEquals("874367", entry.id)
        assertEquals("EdMi", entry.author)
        assertEquals("https://cdn.asurascans.com/profiles/367745.webp", entry.avatarUrl)
        assertEquals("Hello & welcome", entry.text)
        assertEquals(920, entry.upvotes)
        assertEquals(4, entry.downvotes)
        assertEquals(listOf("https://cdn.example/a.webp"), entry.mediaUrls)
        assertEquals(1, entry.replies.size)
        assertEquals("replier", entry.replies[0].author)
        assertEquals("reply text", entry.replies[0].text)
        assertNull(entry.replies[0].avatarUrl)
        assertFalse(page.hasNext)
    }

    @Test
    fun `batcave comments read the server-rendered tree`() {
        val html = """
            <div id="dle-comments-list"><ol class="comments-tree-list">
              <li id="comments-tree-item-100" class="comments-tree-item">
                <div id="comment-id-100"><div class="comment-item js-comm">
                  <div class="comment-item__header d-flex">
                    <a href="/user/ann/" class="js-comm-avatar"><img data-src="//batcave.biz/uploads/fotos/a.jpg" src="data:image/gif;base64,x" alt="ann"></a>
                    <div class="comment-item__meta">
                      <div class="js-comm-author"><a href="/user/ann/">ann</a></div>
                      <div class="comment-item__date">5 December 2026 06:32</div>
                    </div>
                  </div>
                  <div class="comment-item__main"><div class="full-text"><div id="comm-id-100">parent text</div></div></div>
                  <div class="comment-item__footer"><span class="ratingplus">+3</span></div>
                </div></div>
                <ol class="comments-tree-list">
                  <li id="comments-tree-item-101" class="comments-tree-item">
                    <div id="comment-id-101"><div class="comment-item js-comm">
                      <div class="comment-item__header d-flex">
                        <a href="/user/bob/" class="js-comm-avatar"><img data-src="/uploads/fotos/b.jpg" src="data:x" alt="bob"></a>
                        <div class="comment-item__meta">
                          <div class="js-comm-author"><a href="/user/bob/">bob</a></div>
                          <div class="comment-item__date">5 December 2026 07:00</div>
                        </div>
                      </div>
                      <div class="comment-item__main"><div class="full-text"><div id="comm-id-101">child text</div></div></div>
                    </div></div>
                  </li>
                </ol>
              </li>
            </ol></div>
        """.trimIndent()

        val entries = BatCaveParser.parseComments(html, "https://batcave.biz")

        assertEquals(1, entries.size)
        val parent = entries[0]
        assertEquals("100", parent.id)
        assertEquals("ann", parent.author)
        assertEquals("https://batcave.biz/uploads/fotos/a.jpg", parent.avatarUrl)
        assertEquals("parent text", parent.text)
        assertEquals("5 December 2026 06:32", parent.createdLabel)
        assertEquals(3, parent.upvotes)
        assertEquals(1, parent.replies.size)
        assertEquals("bob", parent.replies[0].author)
        assertEquals("child text", parent.replies[0].text)
        assertEquals("https://batcave.biz/uploads/fotos/b.jpg", parent.replies[0].avatarUrl)
    }

    @Test
    fun `batcave form scrapes its hidden state and the question is solved when sure`() {
        val html = """
            <form method="post" name="dle-comments-form" id="dle-comments-form">
              <span id="dle-question">How many days are in a week? (in numbers)</span>
              <input type="hidden" name="post_id" value="561">
              <input type="hidden" name="user_hash" value="abc123">
            </form>
        """.trimIndent()

        val form = BatCaveParser.commentForm(html)
        assertEquals("561", form?.postId)
        assertEquals("abc123", form?.userHash)
        assertEquals("How many days are in a week? (in numbers)", form?.question)

        assertEquals("7", BatCaveParser.solveQuestion("How many days are in a week? (in numbers)"))
        assertEquals("5", BatCaveParser.solveQuestion("What is 2 + 3?"))
        assertEquals("6", BatCaveParser.solveQuestion("What is 3 x 2?"))
        assertNull(BatCaveParser.solveQuestion("What is the airspeed of a swallow?"))
    }

    @Test
    fun `fwn comments read the list payload with children`() {
        val json = """
            {"code":0,"msg":"SUCCESS","data":{"is_end":false,"data_list":[{
              "id":"93197","content":"Great &#039;book&#039;","is_spoiler":"0","agree":"3",
              "created_at":"4 months ago",
              "user_info":{"nickname":"Ironmask","picture":"https://example.com/a.jpg"},
              "child":[{
                "id":"93198","content":"Agreed &amp; more","is_spoiler":"1","agree":"1",
                "created_at":"4 months ago",
                "user_info":{"nickname":"Reader2","picture":""},
                "child":[]
              }]
            }]}}
        """.trimIndent()

        val page = FwnComments.parseList(json)

        assertEquals(1, page.entries.size)
        val entry = page.entries[0]
        assertEquals("93197", entry.id)
        assertEquals("Ironmask", entry.author)
        assertEquals("Great 'book'", entry.text)
        assertEquals(3, entry.upvotes)
        assertEquals("4 months ago", entry.createdLabel)
        assertFalse(entry.spoiler)
        assertEquals(1, entry.replies.size)
        assertEquals("Reader2", entry.replies[0].author)
        assertTrue(entry.replies[0].spoiler)
        assertTrue(page.hasNext)
    }

    @Test
    fun `asura post body carries an uploaded image as the site's composer does`() {
        val plain = JSONObject(AsuraComments.postBody("hello", null, null))
        assertEquals("hello", plain.getString("content"))
        assertFalse(plain.has("media_urls"))
        assertFalse(plain.has("parent_id"))

        val withImage = JSONObject(AsuraComments.postBody("", "42", "https://cdn.example/x.gif"))
        assertEquals("", withImage.getString("content"))
        assertEquals("42", withImage.getString("parent_id"))
        assertEquals("https://cdn.example/x.gif", withImage.getJSONArray("media_urls").getString(0))
        assertEquals("https://cdn.example/x.gif", withImage.getString("image_url"))
    }

    @Test
    fun `upload body is one image part with the file's name and type`() {
        val image = CommentImage(byteArrayOf(1, 2, 3), "image/gif", "reaction.gif")
        assertTrue(image.isGif)
        val body = AsuraComments.uploadBody(image) as MultipartBody
        assertEquals(1, body.size)
        val part = body.part(0)
        val headers = part.headers.toString()
        assertTrue(headers.contains("name=\"image\""))
        assertTrue(headers.contains("reaction.gif"))
        assertEquals("image/gif", part.body.contentType().toString())
    }
}

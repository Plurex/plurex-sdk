package io.plurex.sdk.execution

import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEqualTo
import assertk.assertions.isNull
import java.util.Base64
import org.junit.jupiter.api.Test

class ListingCursorsTest {
  private val fills = ListingCursors("fills", 2)

  private fun codeOf(call: () -> Any?): String? =
      (runCatching { call() }.exceptionOrNull() as? ExecutionHostException)?.error?.code

  private fun encoded(text: String) =
      Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray())

  @Test
  fun `a cursor reads back as the values it was made of`() {
    assertThat(fills.decode(fills.encode("trade-7", "40"))).containsExactly("trade-7", "40")
  }

  @Test
  fun `what the listing did not give out is not a cursor of it`() {
    val notIssued =
        listOf(
            "",
            "trade-7",
            "not base64 !",
            ListingCursors("transactions", 2).encode("trade-7", "40"),
            ListingCursors("fills", 1).encode("trade-7"),
            encoded("fills\ntrade-7\n"),
            encoded("fills\ntrade-7\n40") + "=",
        )
    for (cursor in notIssued) {
      assertThat(codeOf { fills.decode(cursor) }, name = cursor)
          .isEqualTo(ErrorCodes.INVALID_REQUEST)
    }
  }

  @Test
  fun `a value the exchange gave that nothing can be paged by is its failure`() {
    assertThat(codeOf { fills.encode("", "40") }).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
    assertThat(codeOf { fills.encode("a\nb", "40") }).isEqualTo(ErrorCodes.UPSTREAM_FAILURE)
  }

  @Test
  fun `a cursor's count and time are read strictly`() {
    assertThat("40".toCursorCount()).isEqualTo(40)
    assertThat("1700000000000".toCursorMillis()).isEqualTo(1_700_000_000_000)
    assertThat(codeOf { "-1".toCursorCount() }).isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(codeOf { "x".toCursorCount() }).isEqualTo(ErrorCodes.INVALID_REQUEST)
    assertThat(codeOf { "x".toCursorMillis() }).isEqualTo(ErrorCodes.INVALID_REQUEST)
  }

  @Test
  fun `a listing of one page takes no cursor`() {
    assertThat(codeOf { requireNoCursor(null) }).isNull()
    assertThat(codeOf { requireNoCursor("anything") }).isEqualTo(ErrorCodes.INVALID_REQUEST)
  }
}

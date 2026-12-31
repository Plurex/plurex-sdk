package io.plurex.sdk.assets.refresh

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue
import java.math.BigDecimal
import org.junit.jupiter.api.Test

class ExclusionsTest {
  private val known = setOf("PEPE", "BONK", "SHIB", "SATS", "MOG", "OG", "BTC", "J", "C")

  private fun multiple(name: String) = multipleOf(name) { it in known }

  @Test
  fun `a name of A to Z and 0 to 9 can be an identifier, and no other can`() {
    assertThat(listOf("BTC", "1INCH", "0G", "A".repeat(32)).all(::canBeIdentifier)).isTrue()
    assertThat(listOf("龙虾", "btc", "A.B", "A-B", "", "A".repeat(33)).none(::canBeIdentifier))
        .isTrue()
  }

  @Test
  fun `a number before a known name is a multiple of it`() {
    assertThat(multiple("1000PEPE")).isEqualTo(Multiple(BigDecimal(1000), "PEPE"))
    assertThat(multiple("10000SATS")).isEqualTo(Multiple(BigDecimal(10000), "SATS"))
  }

  @Test
  fun `a number and K or M before a known name is thousands or millions of it`() {
    assertThat(multiple("1MBONK")).isEqualTo(Multiple(BigDecimal(1_000_000), "BONK"))
    assertThat(multiple("10KSHIB")).isEqualTo(Multiple(BigDecimal(10_000), "SHIB"))
  }

  @Test
  fun `a name that starts with M is read whole before the M is read as a million`() {
    // OG is a known name too, but this is a million MOG, not a million million OG.
    assertThat(multiple("1000000MOG")).isEqualTo(Multiple(BigDecimal(1_000_000), "MOG"))
  }

  @Test
  fun `a number after a known name is a multiple of it`() {
    assertThat(multiple("SHIB1000")).isEqualTo(Multiple(BigDecimal(1000), "SHIB"))
  }

  @Test
  fun `a number that is not ten, a hundred, a thousand and so on makes no multiple`() {
    assertThat(multiple("1INCH")).isNull()
    assertThat(multiple("2Z")).isNull()
    assertThat(multiple("C98")).isNull()
    assertThat(multiple("200PEPE")).isNull()
    assertThat(multiple("1PEPE")).isNull()
  }

  @Test
  fun `a number beside a name nobody knows is no multiple of a known name`() {
    assertThat(multiple("1000CHEEMS")).isNull()
    assertThat(multiple("VALR10")).isNull()
    assertThat(numbersBefore("1000CHEEMS")).isEqualTo(listOf(Multiple(BigDecimal(1000), "CHEEMS")))
    assertThat(numbersBefore("BTC")).isEmpty()
  }

  @Test
  fun `a known name and then UP, DOWN, BULL or BEAR is a leveraged token`() {
    assertThat(
            listOf("BTCUP", "BTCDOWN", "BTCBULL", "BTCBEAR").all {
              isLeveraged(it) { n -> n in known }
            })
        .isTrue()
  }

  @Test
  fun `a name that only ends as a leveraged token does is not one`() {
    // SYR is not a known name, and J is too short to count.
    assertThat(isLeveraged("SYRUP") { it in known }).isFalse()
    assertThat(isLeveraged("JUP") { it in known }).isFalse()
    assertThat(isLeveraged("BEAR") { it in known }).isFalse()
  }

  @Test
  fun `a name that ends in a number and L or S is a leveraged token`() {
    assertThat(isLeveraged("BTC3L") { it in known }).isTrue()
    assertThat(isLeveraged("ETH2S") { it in known }).isTrue()
    assertThat(isLeveraged("CSOPSAMSUNG2L") { false }).isTrue()
    assertThat(isLeveraged("3L") { false }).isFalse()
    assertThat(isLeveraged("ATLAS") { false }).isFalse()
  }
}

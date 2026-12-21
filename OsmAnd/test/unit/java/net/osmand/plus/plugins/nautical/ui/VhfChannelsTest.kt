package net.osmand.plus.plugins.nautical.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM tests for the pure VHF channel rules extracted from
 * VhfChannelPickerDialog in the U40 logbook/VHF audit round.
 */
class VhfChannelsTest {

	// ---- isValid: the manual channel input rule ----

	@Test
	fun validMarineBandChannels() {
		assertTrue(VhfChannels.isValid("16"))
		assertTrue(VhfChannels.isValid("01"))
		assertTrue(VhfChannels.isValid("28"))
	}

	@Test
	fun validHighBandChannels() {
		assertTrue(VhfChannels.isValid("60"))
		assertTrue(VhfChannels.isValid("72"))
		assertTrue(VhfChannels.isValid("88"))
	}

	@Test
	fun validFourDigitAisStyleChannels() {
		assertTrue(VhfChannels.isValid("1000"))
		assertTrue(VhfChannels.isValid("2087"))
		assertTrue(VhfChannels.isValid("2999"))
	}

	@Test
	fun invalidChannelsAreRejected() {
		assertFalse(VhfChannels.isValid("0"))
		assertFalse(VhfChannels.isValid("29"))
		assertFalse(VhfChannels.isValid("59"))
		assertFalse(VhfChannels.isValid("89"))
		assertFalse(VhfChannels.isValid("3000"))
	}

	@Test
	fun nonNumericAndEmptyInputIsRejected() {
		assertFalse(VhfChannels.isValid(""))
		assertFalse(VhfChannels.isValid("abc"))
		assertFalse(VhfChannels.isValid("ch16"))
	}

	@Test
	fun isValidTrimsInput() {
		assertTrue(VhfChannels.isValid(" 16 "))
	}

	// ---- normalize ----

	@Test
	fun normalizePadsAndTrims() {
		assertEquals("09", VhfChannels.normalize("9"))
		assertEquals("09", VhfChannels.normalize(" 9 "))
		assertEquals("16", VhfChannels.normalize("16"))
	}

	// ---- parseComcha: S-57 facility channel attribute ----

	@Test
	fun parseComchaSplitsOnAllDelimiters() {
		assertEquals(listOf("16", "70", "12"), VhfChannels.parseComcha("16;70,12 / CH"))
	}

	@Test
	fun parseComchaDropsEmptyTokensInsteadOfPaddingThemToZero() {
		// Regression: the inline dialog code padded BEFORE filtering, so
		// "16;;70" produced a phantom channel 00 button.
		assertEquals(listOf("16", "70"), VhfChannels.parseComcha("16;;70"))
	}

	@Test
	fun parseComchaDropsNonNumericTokens() {
		// Values like "Ch 16, 70" or "VHF 12" must not yield a "Ch"/"VHF"
		// button that tunes garbage to the radio.
		assertEquals(listOf("16", "70"), VhfChannels.parseComcha("Ch 16, 70"))
		assertEquals(listOf("12"), VhfChannels.parseComcha("VHF 12"))
	}

	@Test
	fun parseComchaPadsShortTokensAndDedupes() {
		// Dedupe keeps the FIRST occurrence, so order follows the attribute.
		assertEquals(listOf("16", "09"), VhfChannels.parseComcha("16, 9 ,16"))
	}

	@Test
	fun parseComchaHandlesBlankInput() {
		assertEquals(emptyList<String>(), VhfChannels.parseComcha(""))
		assertEquals(emptyList<String>(), VhfChannels.parseComcha("  ;  , "))
	}

	@Test
	fun parseComchaResultIsAlwaysValidOrEmpty() {
		// Every token produced by the parser must be numeric (the dialog
		// builds tune buttons from these values).
		for (raw in listOf("16;;70", "Ch 16, 70/ 9 ", "  12  ", ";;")) {
			VhfChannels.parseComcha(raw).forEach { token ->
				assertTrue(token.toIntOrNull() != null)
			}
		}
	}
}

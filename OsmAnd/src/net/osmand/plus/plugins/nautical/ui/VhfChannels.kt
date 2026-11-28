package net.osmand.plus.plugins.nautical.ui

/**
 * Pure VHF channel parsing and validation rules, extracted from
 * VhfChannelPickerDialog so they are JVM-testable.
 *
 * Channel rules mirror the dialog's historic behavior: the marine band
 * 01-28, the 60-88 range and the four-digit 1000-2999 range are accepted
 * (e.g. AIS channels 2087/2088); everything else is rejected before the
 * channel is sent to the radio.
 *
 * parseComcha also fixes an ordering bug from the inline dialog code:
 * empty tokens were padded ("00") BEFORE the emptiness filter, so a
 * COMCHA attribute like "16;;70" produced a phantom channel 00 button
 * that could be tapped to tune an invalid channel. Empty and non-numeric
 * tokens are now dropped before padding, and duplicates are removed.
 */
object VhfChannels {

	fun isValid(channel: String): Boolean {
		val num = channel.trim().toIntOrNull() ?: return false
		return num in 1..28 || num in 60..88 || num in 1000..2999
	}

	/** Trims and zero-pads a channel to the two-digit radio form ("9" -> "09"). */
	fun normalize(channel: String): String = channel.trim().padStart(2, '0')

	/**
	 * Splits an S-57 COMCHA attribute ("16;70", "Ch 16, 70/12") into
	 * distinct, normalized, numeric-only channel tokens. Empty and
	 * non-numeric tokens are dropped so no phantom channel 00 is produced.
	 */
	fun parseComcha(raw: String): List<String> =
		raw.split(';', ',', ' ', '/')
			.map { it.trim() }
			.filter { it.isNotEmpty() && it.toIntOrNull() != null }
			.map { it.padStart(2, '0') }
			.distinct()
}

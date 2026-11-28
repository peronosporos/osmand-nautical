package net.osmand.plus.plugins.nautical.ui.polar

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.math.abs

class PolarScatterSamplerTest {

	private companion object {
		const val EPS = 1e-9
	}

	@Test
	fun testNullWindAngleYieldsNoSample() {
		assertNull(PolarScatterSampler.sample(trueWindAngleRad = null, speedOverGroundMs = 5.0))
	}

	@Test
	fun testNullSogYieldsNoSample() {
		assertNull(PolarScatterSampler.sample(trueWindAngleRad = Math.toRadians(90.0), speedOverGroundMs = null))
	}

	@Test
	fun testStationaryVesselIsRejected() {
		// 0.25 m/s is about 0.49 kn: below the 0.5 kn floor.
		assertNull(PolarScatterSampler.sample(Math.toRadians(90.0), 0.25))
	}

	@Test
	fun testSogFloorRejectsBelowAndAcceptsAbove() {
		val justBelowMs = (PolarScatterSampler.MIN_SOG_KNOTS - 0.001) / PolarScatterSampler.MS_TO_KNOTS
		val justAboveMs = (PolarScatterSampler.MIN_SOG_KNOTS + 0.001) / PolarScatterSampler.MS_TO_KNOTS
		assertNull(PolarScatterSampler.sample(Math.toRadians(90.0), justBelowMs))
		val accepted = PolarScatterSampler.sample(Math.toRadians(90.0), justAboveMs)
		requireNotNull(accepted)
		assertEquals(90.0, accepted.first, EPS)
	}

	@Test
	fun testNormalSampleConvertsToKnotsAndDegrees() {
		val sogKn = 6.0
		val sogMs = sogKn / PolarScatterSampler.MS_TO_KNOTS
		val sample = PolarScatterSampler.sample(Math.toRadians(120.0), sogMs)
		requireNotNull(sample)
		assertEquals(120.0, sample.first, EPS)
		assertEquals(sogKn, sample.second, EPS)
	}

	@Test
	fun testNegativeAngleIsFoldedBySymmetry() {
		val sample = PolarScatterSampler.sample(Math.toRadians(-100.0), 3.0)
		requireNotNull(sample)
		assertEquals(100.0, sample.first, EPS)
	}

	@Test
	fun testAngleBeyond180IsFoldedToSymmetricRange() {
		val sample = PolarScatterSampler.sample(Math.toRadians(200.0), 3.0)
		requireNotNull(sample)
		assertEquals(160.0, sample.first, EPS)
	}

	@Test
	fun testNegativeAngleBeyond180IsFoldedToSymmetricRange() {
		val sample = PolarScatterSampler.sample(Math.toRadians(-200.0), 3.0)
		requireNotNull(sample)
		assertEquals(160.0, sample.first, EPS)
	}

	@Test
	fun testFullCircleWrapsAround() {
		// 720 degrees is two full turns: the fold yields 0 degrees.
		val sample = PolarScatterSampler.sample(Math.toRadians(720.0), 3.0)
		requireNotNull(sample)
		assertEquals(0.0, sample.first, EPS)
	}

	@Test
	fun testAppendCapsByEvictingOldestPoints() {
		val points = mutableListOf<Pair<Double, Double>>()
		val max = 10
		for (i in 0 until 25) {
			PolarScatterSampler.append(points, Pair(i.toDouble(), 1.0), max)
		}
		assertEquals(max, points.size)
		// The oldest 15 samples must have been evicted.
		assertEquals(15.0, points.first().first, EPS)
		assertEquals(24.0, points.last().first, EPS)
	}

	@Test
	fun testAppendBelowCapKeepsEverything() {
		val points = mutableListOf<Pair<Double, Double>>()
		for (i in 0 until 5) {
			PolarScatterSampler.append(points, Pair(i.toDouble(), 1.0), 500)
		}
		assertEquals(5, points.size)
		assertEquals(0.0, points.first().first, EPS)
		assertEquals(4.0, points.last().first, EPS)
	}

	@Test
	fun testSamplerMatchesLegacySheetMath() {
		// Regression guard: the old inline sheet code was
		// abs(Math.toDegrees(rad) % 360).let { if (it > 180) 360 - it else it }.
		val twaRad = Math.toRadians(213.0)
		val legacy = abs(Math.toDegrees(twaRad) % 360.0).let { if (it > 180.0) 360.0 - it else it }
		val sample = PolarScatterSampler.sample(twaRad, 2.58)
		requireNotNull(sample)
		assertEquals(legacy, sample.first, EPS)
	}
}

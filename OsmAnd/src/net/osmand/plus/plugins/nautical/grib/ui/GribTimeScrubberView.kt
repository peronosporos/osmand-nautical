package net.osmand.plus.plugins.nautical.grib.ui

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.AttributeSet
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import net.osmand.plus.OsmandApplication
import net.osmand.plus.R
import net.osmand.plus.plugins.nautical.NauticalPlugin
import net.osmand.plus.plugins.nautical.di.SailingDependencyContainer
import net.osmand.plus.plugins.nautical.grib.parser.TimeStepGrid
import net.osmand.plus.plugins.nautical.grib.repository.GribRepository
import net.osmand.plus.plugins.nautical.grib.repository.GribStatus
import net.osmand.plus.plugins.nautical.map.layers.OceanographicGribMapLayer
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.TimeUnit

/**
 * Floating GRIB Time-Scrubber widget allowing live scrubbing of GRIB forecast hours
 * (+0h, +3h, +6h, +12h, +24h, etc.) with Play/Pause animation loop.
 */
class GribTimeScrubberView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : FrameLayout(context, attrs, defStyleAttr) {

    private val playPauseButton: ImageView
    private val prevStepButton: ImageView
    private val nextStepButton: ImageView
    private val closeButton: ImageView
    private val timeSeekBar: SeekBar
    private val timeLabelView: TextView
    private val statusBadgeView: TextView

    private var viewScope: CoroutineScope? = null
    private var playbackJob: Job? = null
    private var isPlaying = false

    private var timeSteps: List<TimeStepGrid> = emptyList()
    private var currentStepIndex = 0
    private var baseTimestamp = 0L

    private val dateFormat = SimpleDateFormat("EEE HH:mm 'UTC'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    init {
        val density = context.resources.displayMetrics.density

        // Root container styling
        layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        val padH = (12f * density).toInt()
        val padV = (8f * density).toInt()

        val cardLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val lp = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                val marginH = (10f * density).toInt()
                val marginV = (4f * density).toInt()
                setMargins(marginH, marginV, marginH, marginV)
            }
            layoutParams = lp

            val shape = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 10f * density
                setColor(ContextCompat.getColor(context, R.color.nautical_grib_scrubber_card))
                setStroke((1.5f * density).toInt(), ContextCompat.getColor(context, R.color.nautical_grib_scrubber_border))
            }
            background = shape
            setPadding(padH, padV, padH, padV)
            elevation = 6f * density
        }

        // Top Row: [Status Badge] + [Forecast Timestamp] + [Close Button]
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        statusBadgeView = TextView(context).apply {
            text = context.getString(R.string.nautical_grib_forecast_title)
            setTextColor(ContextCompat.getColor(context, R.color.nautical_grib_scrubber_accent))
            textSize = 10.5f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            val badgePadH = (6f * density).toInt()
            val badgePadV = (2f * density).toInt()
            setPadding(badgePadH, badgePadV, badgePadH, badgePadV)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 4f * density
                setColor(ContextCompat.getColor(context, R.color.nautical_grib_scrubber_accent_bg))
            }
        }
        topRow.addView(statusBadgeView)

        timeLabelView = TextView(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                leftMargin = (8f * density).toInt()
            }
            setTextColor(Color.WHITE)
            textSize = 13.5f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            text = context.getString(R.string.nautical_grib_loading)
        }
        topRow.addView(timeLabelView)

        closeButton = ImageView(context).apply {
            val size = (24f * density).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                leftMargin = (6f * density).toInt()
            }
            setImageResource(R.drawable.ic_action_remove_dark)
            setColorFilter(ContextCompat.getColor(context, R.color.nautical_grib_scrubber_close))
            setOnClickListener {
                stopPlayback()
                resetToLive()
                visibility = View.GONE
            }
        }
        topRow.addView(closeButton)
        cardLayout.addView(topRow)

        // Bottom Controls Row: [Prev] [Play/Pause] [Next] [SeekBar]
        val controlsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = (6f * density).toInt()
            }
        }

        // Prev Step Button (<)
        prevStepButton = ImageView(context).apply {
            val size = (32f * density).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                rightMargin = (4f * density).toInt()
            }
            setImageResource(R.drawable.ic_arrow_back)
            setColorFilter(Color.WHITE)
            setOnClickListener {
                stopPlayback()
                stepRelative(-1)
            }
        }
        controlsRow.addView(prevStepButton)

        // Play/Pause Button
        playPauseButton = ImageView(context).apply {
            val size = (36f * density).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                rightMargin = (4f * density).toInt()
            }
            setImageResource(R.drawable.ic_play_dark)
            setColorFilter(ContextCompat.getColor(context, R.color.nautical_grib_scrubber_accent))
            setOnClickListener {
                togglePlayback()
            }
        }
        controlsRow.addView(playPauseButton)

        // Next Step Button (>)
        nextStepButton = ImageView(context).apply {
            val size = (32f * density).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                rightMargin = (8f * density).toInt()
            }
            setImageResource(R.drawable.ic_action_profile_next)
            setColorFilter(Color.WHITE)
            setOnClickListener {
                stopPlayback()
                stepRelative(1)
            }
        }
        controlsRow.addView(nextStepButton)

        // Time Slider / SeekBar
        timeSeekBar = SeekBar(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            max = 0
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        stopPlayback()
                        applyStep(progress)
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        controlsRow.addView(timeSeekBar)

        cardLayout.addView(controlsRow)
        addView(cardLayout)

        refreshGribData()
    }

    fun refreshGribData() {
        val repo = SailingDependencyContainer.gribRepository ?: return
        val grid = repo.gridData
        if (grid != null && grid.timeSteps.isNotEmpty()) {
            timeSteps = grid.timeSteps.sortedBy { it.timestamp }
            baseTimestamp = timeSteps.first().timestamp
            timeSeekBar.max = (timeSteps.size - 1).coerceAtLeast(0)
            applyStep(currentStepIndex.coerceIn(0, timeSeekBar.max))
        } else {
            timeLabelView.text = context.getString(R.string.nautical_grib_no_steps)
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        // The scrubber can be detached and re-attached (HUD slot
        // arbitration, map recreation), so the scope is recreated on
        // every attach instead of being cancelled once and left dead.
        viewScope?.cancel()
        viewScope = CoroutineScope(Dispatchers.Main.immediate + SupervisorJob())
        refreshGribData()
    }

    override fun onDetachedFromWindow() {
        stopPlayback()
        viewScope?.cancel()
        viewScope = null
        super.onDetachedFromWindow()
    }

    fun togglePlayback() {
        if (isPlaying) {
            stopPlayback()
        } else {
            startPlayback()
        }
    }

    fun startPlayback() {
        if (timeSteps.isEmpty()) return
        val scope = viewScope ?: return
        isPlaying = true
        playPauseButton.setImageResource(R.drawable.ic_pause)
        playbackJob?.cancel()
        playbackJob = scope.launch {
            while (isActive && isPlaying) {
                delay(1500L) // 1.5 seconds per forecast frame
                val nextIdx = (currentStepIndex + 1) % timeSteps.size
                applyStep(nextIdx)
            }
        }
    }

    fun stopPlayback() {
        isPlaying = false
        playbackJob?.cancel()
        playbackJob = null
        playPauseButton.setImageResource(R.drawable.ic_play_dark)
    }

    fun stepRelative(offset: Int) {
        if (timeSteps.isEmpty()) return
        val newIdx = (currentStepIndex + offset).coerceIn(0, timeSteps.size - 1)
        applyStep(newIdx)
    }

    private fun applyStep(index: Int) {
        if (timeSteps.isEmpty()) return
        currentStepIndex = index.coerceIn(0, timeSteps.size - 1)
        timeSeekBar.progress = currentStepIndex

        val step = timeSteps[currentStepIndex]
        val stepTime = step.timestamp
        val offsetHours = ((stepTime - baseTimestamp) / 3600000L).toInt()

        val formattedDate = dateFormat.format(Date(stepTime))
        val offsetLabel = if (offsetHours >= 0) "+${offsetHours}h" else "${offsetHours}h"
        timeLabelView.text = "$formattedDate ($offsetLabel)"

        // Update GRIB map layer selected timestamp
        val plugin = NauticalPlugin.getInstance()
        plugin?.layerManager?.oceanographicGribMapLayer?.selectedTimestamp = stepTime
    }

    private fun resetToLive() {
        val plugin = NauticalPlugin.getInstance()
        plugin?.layerManager?.oceanographicGribMapLayer?.selectedTimestamp = null
    }
}

// mpv-android-changes::file
package `is`.xyz.mpv

import android.app.Activity
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import java.io.File
import java.util.Locale
import java.util.concurrent.Executors

internal class CaptureController(
    private val activity: MPVActivity,
    private val player: MPVView,
    private val pauseForDialog: () -> StateRestoreCallback,
    private val onMenuVisibilityChanged: () -> Unit
) {
    private data class Marker(val path: String, val generation: Long, val time: Double)

    @Volatile private var generation = 0L
    @Volatile private var marker: Marker? = null
    @Volatile private var closed = false
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var busy = false
    private var pendingSave: File? = null
    private var menu: PopupWindow? = null

    val isMenuShowing: Boolean
        get() = menu?.isShowing == true

    private val saveLauncher = activity.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val file = pendingSave ?: return@registerForActivityResult
        pendingSave = null
        val destination = result.data?.data
        if (result.resultCode != Activity.RESULT_OK || destination == null) {
            offerSave(file, activity.getString(R.string.capture_save_cancelled))
        } else {
            save(file, destination)
        }
    }

    fun onFileStarted() {
        generation++
        marker = null
    }

    fun close() {
        closed = true
        menu?.dismiss()
        // Let already confirmed work finish even if the player is closed.
        executor.shutdown()
    }

    fun showMenu(anchor: View) {
        if (isMenuShowing) {
            menu?.dismiss()
            return
        }
        val density = activity.resources.displayMetrics.density
        val root = anchor.rootView
        val visibleFrame = Rect()
        root.getWindowVisibleDisplayFrame(visibleFrame)
        val gap = (8 * density).toInt()
        // Reserve room for both menus even on a narrow phone panel.
        val menuWidth = minOf((260 * density).toInt(), (visibleFrame.width() - gap) / 2)
        val anchorLocation = IntArray(2)
        anchor.getLocationOnScreen(anchorLocation)
        val mainOffset = (visibleFrame.left + 2 * menuWidth + gap - anchorLocation[0] - anchor.width)
            .coerceAtLeast(0)
        var recordPopup: PopupWindow? = null

        fun menuContent(): LinearLayout {
            return LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                val padding = (12 * density).toInt()
                setPadding(padding, padding, padding, padding)
                setBackgroundColor(android.graphics.Color.rgb(40, 40, 40))
            }
        }
        fun menuPopup(content: LinearLayout, width: Int): PopupWindow {
            return PopupWindow(content, width, LinearLayout.LayoutParams.WRAP_CONTENT, true).apply {
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                elevation = 12 * density
                isOutsideTouchable = true
                inputMethodMode = PopupWindow.INPUT_METHOD_NOT_NEEDED
            }
        }
        fun measureMenu(popup: PopupWindow, maxHeight: Int) {
            // PopupWindow positions WRAP_CONTENT using the negative layout constant,
            // not the content height. Measure before asking it to fit above/below the anchor.
            popup.contentView.measure(
                View.MeasureSpec.makeMeasureSpec(popup.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST)
            )
            popup.height = popup.contentView.measuredHeight
        }
        fun button(parent: LinearLayout, title: Int, action: () -> Unit): Button {
            val button = Button(activity, null, android.R.attr.borderlessButtonStyle).apply {
                setText(title)
                setTextColor(android.graphics.Color.WHITE)
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setOnClickListener { action() }
            }
            parent.addView(button, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            return button
        }
        val content = menuContent()
        val popup = menuPopup(content, menuWidth)
        val layoutListener = View.OnLayoutChangeListener { _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
            if (right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop) {
                popup.dismiss()
            }
        }
        popup.setOnDismissListener {
            root.removeOnLayoutChangeListener(layoutListener)
            recordPopup?.dismiss()
            menu = null
            if (!closed) {
                onMenuVisibilityChanged()
            }
        }
        button(content, R.string.capture_screenshot) {
            popup.dismiss()
            showSettings(false)
        }
        val record = button(content, R.string.capture_record) {}
        val protection = CheckBox(activity).apply {
            setText(R.string.brightness_protection)
            setTextColor(android.graphics.Color.WHITE)
            isChecked = BrightnessGuard.isEnabled(activity)
            setOnClickListener {
                try {
                    BrightnessGuard.setEnabled(activity, isChecked)
                } catch (error: Exception) {
                    isChecked = !isChecked
                    Toast.makeText(activity, error.localizedMessage, Toast.LENGTH_LONG).show()
                }
            }
        }
        content.addView(protection, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        record.setOnClickListener {
            if (recordPopup?.isShowing == true) {
                recordPopup?.dismiss()
                return@setOnClickListener
            }

            root.getWindowVisibleDisplayFrame(visibleFrame)
            val parentLocation = IntArray(2)
            val recordLocation = IntArray(2)
            val rootLocation = IntArray(2)
            content.getLocationOnScreen(parentLocation)
            record.getLocationOnScreen(recordLocation)
            root.getLocationOnScreen(rootLocation)

            val submenu = menuContent()
            val sidePopup = menuPopup(submenu, menuWidth).apply {
                // Keep the main menu clickable while the submenu is open.
                isOutsideTouchable = false
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    setTouchModal(false)
                } else {
                    isFocusable = false
                }
                setOnDismissListener { recordPopup = null }
            }
            button(submenu, R.string.capture_begin) {
                popup.dismiss()
                markBegin()
            }
            button(submenu, R.string.capture_end) {
                popup.dismiss()
                showSettings(true)
            }
            measureMenu(sidePopup, visibleFrame.height())
            val x = parentLocation[0] - gap - sidePopup.width
            val y = (recordLocation[1] - submenu.paddingTop)
                .coerceIn(visibleFrame.top, visibleFrame.bottom - sidePopup.height)
            recordPopup = sidePopup
            // Both popups belong to the player window. Convert screen coordinates to
            // that window, rather than positioning relative to the main popup's window.
            sidePopup.showAtLocation(root, Gravity.TOP or Gravity.LEFT,
                x - rootLocation[0], y - rootLocation[1])
        }
        measureMenu(popup, popup.getMaxAvailableHeight(anchor))
        menu = popup
        popup.showAsDropDown(anchor, mainOffset, 0, Gravity.RIGHT)
        root.addOnLayoutChangeListener(layoutListener)
        onMenuVisibilityChanged()
    }

    private fun markBegin() {
        val path = MPVLib.getPropertyString("path")
        val time = player.timePos
        if (path == null || time == null || MPVLib.getPropertyBoolean("seekable") != true) {
            toast(R.string.capture_seekable_required)
            return
        }
        marker = Marker(path, generation, time)
        Toast.makeText(activity, activity.getString(R.string.capture_marked, timestamp(time)), Toast.LENGTH_LONG).show()
    }

    private fun showSettings(recording: Boolean) {
        if (busy || pendingSave != null) {
            toast(R.string.capture_busy)
            return
        }
        val path = MPVLib.getPropertyString("path")
        if (path == null || player.vid == -1) {
            toast(R.string.capture_video_required)
            return
        }
        val start = marker
        val end = player.timePos
        val currentGeneration = generation
        if (recording && (start == null || start.path != path || start.generation != currentGeneration)) {
            toast(R.string.capture_begin_required)
            return
        }
        if (recording && (end == null || end <= start!!.time)) {
            toast(R.string.capture_invalid_interval)
            return
        }
        val restore = pauseForDialog()
        player.loadTracks()
        val interval = if (recording) activity.getString(R.string.capture_interval,
            timestamp(start!!.time), timestamp(end!!)) else null
        CaptureDialog(activity, recording, player.tracks.getValue("audio").toList(), player.aid, interval,
            onConfirm = { settings, audio ->
                if (generation != currentGeneration || MPVLib.getPropertyString("path") != path) {
                    toast(R.string.capture_source_changed)
                    false
                } else {
                    confirm(settings, recording, path, start?.time ?: 0.0, end ?: 0.0, audio)
                    true
                }
            },
            onDismiss = {
                if (!closed && generation == currentGeneration) {
                    restore()
                }
            }).show()
    }

    private fun confirm(settings: CaptureSettings, recording: Boolean, path: String, start: Double, end: Double, audioId: Int) {
        val clip = if (recording) {
            val video = CaptureTrack.read("video", player.vid)
            val width = MPVLib.getPropertyInt("video-params/w") ?: 0
            val height = MPVLib.getPropertyInt("video-params/h") ?: 0
            val pixelFormat = MPVLib.getPropertyString("video-params/hw-pixelformat")
                ?: MPVLib.getPropertyString("video-params/pixelformat")
            val gifCanCopy = video.codec == "h264" && width in 2..1280 && height in 2..1280 &&
                width % 2 == 0 && height % 2 == 0 &&
                MPVLib.getPropertyDouble("video-params/par") == 1.0 &&
                pixelFormat in setOf("yuv420p", "nv12")
            val headers = MPVLib.getPropertyInt("http-header-fields/count")?.let { count ->
                (0 until count).mapNotNull { MPVLib.getPropertyString("http-header-fields/$it") }
            }.orEmpty()
            ClipRequest(path, start, end, video,
                if (audioId == -1) null else CaptureTrack.read("audio", audioId),
                gifCanCopy,
                MPVLib.getPropertyString("user-agent"), MPVLib.getPropertyString("referrer"), headers)
        } else null
        val extension = if (recording) {
            if (settings.sendAsGif || (settings.telegram && !settings.sendAsDocument)) "mp4" else "mkv"
        } else {
            "png"
        }
        val directory = File(activity.cacheDir, "captures")
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create the capture directory." }
        val output = File.createTempFile("mpv-", ".$extension", directory)
        try {
            if (!recording) {
                // Capture the displayed frame on Confirm, before the dialog resumes playback.
                val status = BrightnessGuard.captureOriginal(activity) {
                    MPVLib.commandWithResult(arrayOf("screenshot-to-file", output.path,
                        if (settings.subtitles) "subtitles" else "video"))
                }
                check(status >= 0 && output.length() > 0) { "mpv could not capture the current frame (error $status)." }
            }
        } catch (error: Exception) {
            output.delete()
            throw error
        }
        val clipExporter = ClipExporter(activity.applicationContext)
        val telegramUpload = TelegramUpload()
        busy = true
        executor.execute {
            var exported = !recording
            var deliveryFile = output
            try {
                if (clip != null) {
                    clipExporter.export(clip, settings, output)
                    exported = true
                }
                if (settings.telegram) {
                    if (!recording && !settings.sendAsDocument && output.length() > 9_900_000L) {
                        // Convert the captured PNG so the fallback contains exactly the same frame.
                        deliveryFile = encodeJpegPhoto(output)
                    }
                    telegramUpload.send(deliveryFile, settings, recording)
                    if (deliveryFile != output) {
                        deliveryFile.delete()
                    }
                    output.delete()
                    completed(R.string.capture_sent)
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    writeLocal(output)
                    completed(R.string.capture_saved)
                } else {
                    onUi {
                        busy = false
                        chooseDestination(output)
                    }
                }
            } catch (error: Exception) {
                if (deliveryFile != output) {
                    deliveryFile.delete()
                }
                if (!exported) {
                    output.delete()
                }
                failed(if (exported) output else null, error)
            }
        }
    }

    private fun encodeJpegPhoto(png: File): File {
        val bitmap = BitmapFactory.decodeFile(png.path)
            ?: error("Could not read the captured PNG for JPEG conversion.")
        try {
            val jpeg = File.createTempFile("mpv-", ".jpg", png.parentFile)
            try {
                jpeg.outputStream().use { stream ->
                    check(bitmap.compress(Bitmap.CompressFormat.JPEG, 100, stream)) {
                        "Could not encode the screenshot as JPEG."
                    }
                }
                return jpeg
            } catch (error: Exception) {
                jpeg.delete()
                throw error
            }
        } finally {
            bitmap.recycle()
        }
    }

    private fun chooseDestination(file: File) {
        busy = true
        pendingSave = file
        try {
            saveLauncher.launch(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = mimeType(file)
                putExtra(Intent.EXTRA_TITLE, file.name)
            })
        } catch (error: Exception) {
            pendingSave = null
            offerSave(file, activity.getString(R.string.capture_picker_failed, error.localizedMessage))
        }
    }

    private fun saveLocally(file: File) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            save(file)
        } else {
            chooseDestination(file)
        }
    }

    private fun mimeType(file: File): String = when (file.extension) {
        "png" -> "image/png"
        "jpg" -> "image/jpeg"
        "mp4" -> "video/mp4"
        else -> "video/x-matroska"
    }

    private fun save(file: File, destination: Uri? = null) {
        busy = true
        executor.execute {
            try {
                writeLocal(file, destination)
                completed(R.string.capture_saved)
            } catch (error: Exception) {
                failed(file, error)
            }
        }
    }

    // Called on the capture worker so a confirmed local save can finish after the player closes.
    private fun writeLocal(file: File, destination: Uri? = null) {
        val resolver = activity.applicationContext.contentResolver
        var created: Uri? = null
        try {
            val uri = if (destination != null) {
                destination
            } else {
                check(Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                val video = mimeType(file).startsWith("video/")
                val collection = if (video) {
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                } else {
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                }
                val directory = if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType(file))
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "$directory/mpv")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                checkNotNull(resolver.insert(collection, values)) { "Cannot create a file in Local Storage." }
                    .also { created = it }
            }
            resolver.openOutputStream(uri, "wt").use { output ->
                checkNotNull(output) { "Cannot open the selected destination." }
                file.inputStream().use { it.copyTo(output, 64 * 1024) }
            }
            if (created != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                resolver.update(uri, ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null)
            }
            file.delete()
        } catch (error: Exception) {
            created?.let { uri ->
                try {
                    resolver.delete(uri, null, null)
                } catch (_: Exception) {
                    // Preserve the original write failure for the recovery dialog.
                }
            }
            throw error
        }
    }

    private fun completed(message: Int) {
        handler.post {
            busy = false
            toast(message)
        }
    }

    private fun failed(file: File?, error: Exception) {
        handler.post {
            busy = false
            val message = error.localizedMessage ?: activity.getString(R.string.capture_failed)
            if (closed || activity.isFinishing || activity.isDestroyed) {
                Toast.makeText(activity.applicationContext, message, Toast.LENGTH_LONG).show()
            } else if (file != null) {
                offerSave(file, message)
            } else {
                AlertDialog.Builder(activity).setTitle(R.string.capture_failed)
                    .setMessage(message)
                    .setPositiveButton(android.R.string.ok, null).show()
            }
        }
    }

    private fun offerSave(file: File, message: String) {
        busy = true
        AlertDialog.Builder(activity)
            .setTitle(R.string.capture_save_copy)
            .setMessage(message)
            .setPositiveButton(R.string.capture_local) { _, _ -> saveLocally(file) }
            .setNegativeButton(R.string.capture_discard) { _, _ ->
                file.delete()
                busy = false
            }
            .setCancelable(false)
            .show()
    }

    private fun onUi(action: () -> Unit) {
        handler.post {
            if (!closed && !activity.isFinishing && !activity.isDestroyed) {
                action()
            }
        }
    }

    private fun toast(message: Int) {
        Toast.makeText(activity.applicationContext, message, Toast.LENGTH_LONG).show()
    }

    private fun timestamp(seconds: Double): String {
        val whole = seconds.toLong()
        return String.format(Locale.ROOT, "%02d:%02d:%06.3f", whole / 3600, whole / 60 % 60, seconds % 60)
    }
}

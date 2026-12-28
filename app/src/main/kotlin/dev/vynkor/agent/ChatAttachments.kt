package dev.vynkor.agent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.widget.PopupMenu
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import dev.vynkor.agent.agent.Attachment
import dev.vynkor.agent.agent.AttachmentStore
import dev.vynkor.agent.databinding.ActivityChatBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * ACTION_IMAGE_CAPTURE with the output-URI grants spelled out. Android 17
 * stops granting them implicitly (enforced for apps targeting 18); without
 * the flags the camera app cannot write the photo into our FileProvider.
 */
private class TakePictureWithGrants : ActivityResultContracts.TakePicture() {
    override fun createIntent(context: Context, input: Uri): Intent =
        super.createIntent(context, input).addFlags(
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
}

/**
 * Attachments waiting in the composer: the pickers and the camera, copying
 * the bytes in, the chips. Create it with the activity (it registers result
 * launchers); [binding] is only read once the layout is there.
 */
internal class ChatAttachments(
    private val activity: AppCompatActivity,
    private val binding: () -> ActivityChatBinding,
    private val chatId: () -> String,
    private val onChanged: () -> Unit,
    private val onAdded: (Attachment) -> Unit = {},
) {

    private val pending = mutableListOf<Attachment>()

    val isEmpty: Boolean get() = pending.isEmpty()

    private val mediaPicker =
        activity.registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            uri?.let { add(it, null, null) }
        }

    private val filePicker =
        activity.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            uris?.forEach { uri -> add(uri, null, null) }
        }

    private var pendingCameraFile: java.io.File? = null

    private var pendingAutoAction: String? = null

    private val cameraPermissionLauncher =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) launchCameraCapture() else activity.snack(R.string.camera_denied)
        }

    private val cameraLauncher =
        activity.registerForActivityResult(TakePictureWithGrants()) { ok ->
            val file = pendingCameraFile
            pendingCameraFile = null
            if (ok && file != null && file.length() > 0) {
                add(
                    Uri.fromFile(file),
                    displayName = "photo_${System.currentTimeMillis() / 1000}.jpg",
                    mimeHint = "image/jpeg",
                ) { runCatching { file.delete() } }
            }
        }

    /** Hands the attachments to a message being sent and empties the composer. */
    fun take(): List<Attachment> = pending.toList().also { clear() }

    fun showMenu() {
        val popup = PopupMenu(activity, binding().attachButton)
        popup.menu.add(0, 1, 0, R.string.attach_camera_photo)
        popup.menu.add(0, 2, 1, R.string.attach_photo)
        popup.menu.add(0, 3, 2, R.string.attach_file)
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> {
                    captureWithPermission()
                    true
                }
                2 -> {
                    mediaPicker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo),
                    )
                    true
                }
                3 -> {
                    filePicker.launch(arrayOf("*/*"))
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    /**
     * The manifest declares CAMERA, so ACTION_IMAGE_CAPTURE needs the runtime
     * grant on modern Android even though the system camera app does the work.
     */
    fun captureWithPermission() {
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            launchCameraCapture()
        } else {
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun launchCameraCapture() {
        val dir = java.io.File(activity.cacheDir, "camera").apply { mkdirs() }
        val target = java.io.File(dir, "pending_${System.currentTimeMillis()}.jpg")
        pendingCameraFile = target
        val ok = runCatching {
            cameraLauncher.launch(
                androidx.core.content.FileProvider.getUriForFile(
                    activity,
                    "${activity.packageName}.fileprovider",
                    target,
                ),
            )
        }
        if (ok.isFailure) {
            pendingCameraFile = null
            activity.snack(R.string.camera_capture_failed)
        }
    }

    /**
     * Copies off the main thread (up to 100 MB — the old inline copy could
     * ANR). A chat switched meanwhile gets nothing; the orphan is removed.
     */
    private fun add(uri: Uri, displayName: String?, mimeHint: String?, afterCopy: () -> Unit = {}) {
        val target = chatId()
        activity.lifecycleScope.launch {
            val attachment = withContext(Dispatchers.IO) {
                AttachmentStore.copyIn(activity, target, uri, displayName, mimeHint)
            }
            afterCopy()
            if (attachment == null) {
                activity.snack(R.string.attachment_failed_copy_generic)
                return@launch
            }
            if (chatId() != target) {
                AttachmentStore.deleteAll(activity, target, listOf(attachment))
                return@launch
            }
            pending.add(attachment)
            renderChips()
            onAdded(attachment)
        }
    }

    private fun renderChips() {
        val group: ChipGroup = binding().pendingAttachments
        group.removeAllViews()
        pending.forEach { attachment ->
            val chip = Chip(ContextThemeWrapper(activity, com.google.android.material.R.style.Widget_Material3_Chip_Input))
            chip.text = "${attachment.name} · ${attachment.humanSize()}"
            chip.isCloseIconVisible = true
            chip.closeIconContentDescription = activity.getString(R.string.attachment_remove)
            chip.setOnCloseIconClickListener {
                AttachmentStore.deleteAll(activity, chatId(), listOf(attachment))
                pending.remove(attachment)
                renderChips()
            }
            group.addView(chip)
        }
        onChanged()
    }

    fun save(out: Bundle) {
        if (pending.isEmpty()) return
        out.putStringArrayList(STATE_ATT_IDS, ArrayList(pending.map { it.id }))
        out.putStringArrayList(STATE_ATT_NAMES, ArrayList(pending.map { it.name }))
        out.putStringArrayList(STATE_ATT_MIMES, ArrayList(pending.map { it.mime }))
        out.putLongArray(STATE_ATT_SIZES, pending.map { it.sizeBytes }.toLongArray())
    }

    fun restore(state: Bundle) {
        val ids = state.getStringArrayList(STATE_ATT_IDS) ?: return
        val names = state.getStringArrayList(STATE_ATT_NAMES) ?: return
        val mimes = state.getStringArrayList(STATE_ATT_MIMES) ?: return
        val sizes = state.getLongArray(STATE_ATT_SIZES) ?: return
        ids.indices.forEach { i ->
            val attachment = Attachment(ids[i], names[i], mimes[i], sizes[i])
            // Skip entries whose bytes are gone (e.g. swept after process death).
            if (AttachmentStore.fileFor(activity, chatId(), attachment).exists()) {
                pending.add(attachment)
            }
        }
        renderChips()
    }

    private fun clear() {
        pending.clear()
        binding().pendingAttachments.removeAllViews()
        onChanged()
    }

    fun discard() {
        AttachmentStore.deleteAll(activity, chatId(), pending.toList())
        clear()
    }

    fun open(chatId: String, attachment: Attachment) {
        val intent = AttachmentStore.viewIntent(activity, chatId, attachment)
        if (intent == null) {
            activity.snack(R.string.file_view_failed)
            return
        }
        runCatching { activity.startActivity(intent) }.onFailure { activity.snack(R.string.file_view_failed) }
    }

    private companion object {
        const val STATE_ATT_IDS = "state_att_ids"
        const val STATE_ATT_NAMES = "state_att_names"
        const val STATE_ATT_MIMES = "state_att_mimes"
        const val STATE_ATT_SIZES = "state_att_sizes"
    }
}

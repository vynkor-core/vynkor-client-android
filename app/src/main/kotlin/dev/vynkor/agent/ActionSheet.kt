package dev.vynkor.agent

import android.content.res.ColorStateList
import android.view.ViewGroup
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.color.MaterialColors
import dev.vynkor.agent.databinding.ItemActionBinding
import dev.vynkor.agent.databinding.ItemActionQuickBinding
import dev.vynkor.agent.databinding.SheetActionsBinding

/** A menu at the bottom of the screen: frequent actions as big buttons, the rest as rows, deleting apart in red. */
internal class ActionSheet(
    private val activity: AppCompatActivity,
    title: CharSequence? = null,
    subtitle: CharSequence? = null,
) {
    private val dialog = BottomSheetDialog(activity)
    private val content = SheetActionsBinding.inflate(activity.layoutInflater)

    init {
        content.sheetTitle.text = title
        content.sheetTitle.isVisible = !title.isNullOrBlank()
        content.sheetSubtitle.text = subtitle
        content.sheetSubtitle.isVisible = !subtitle.isNullOrBlank()
    }

    fun quick(@DrawableRes icon: Int, @StringRes label: Int, action: () -> Unit) = apply {
        val button = ItemActionQuickBinding.inflate(activity.layoutInflater, content.quickActions, true).root
        button.setIconResource(icon)
        button.setText(label)
        button.setOnClickListener { pick(action) }
    }

    fun row(@DrawableRes icon: Int, @StringRes label: Int, value: String? = null, action: () -> Unit) = apply {
        add(content.actions, icon, label, value, action)
    }

    fun danger(@DrawableRes icon: Int, @StringRes label: Int, action: () -> Unit) = apply {
        val red = MaterialColors.getColor(content.root, androidx.appcompat.R.attr.colorError)
        add(content.dangerActions, icon, label, null, action).apply {
            actionLabel.setTextColor(red)
            actionIcon.imageTintList = ColorStateList.valueOf(red)
        }
    }

    fun onClosed(action: () -> Unit) = apply { dialog.setOnDismissListener { action() } }

    fun show() {
        content.quickActions.isVisible = content.quickActions.childCount > 0
        content.actionsCard.isVisible = content.actions.childCount > 0
        content.dangerCard.isVisible = content.dangerActions.childCount > 0
        dialog.setContentView(content.root)
        dialog.behavior.skipCollapsed = true
        dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        dialog.show()
    }

    private fun add(to: ViewGroup, icon: Int, label: Int, value: String?, action: () -> Unit): ItemActionBinding =
        ItemActionBinding.inflate(activity.layoutInflater, to, true).apply {
            actionIcon.setImageResource(icon)
            actionIcon.imageTintList = ColorStateList.valueOf(
                MaterialColors.getColor(root, com.google.android.material.R.attr.colorOnSurfaceVariant),
            )
            actionLabel.setText(label)
            actionValue.text = value
            actionValue.isVisible = !value.isNullOrBlank()
            root.setOnClickListener { pick(action) }
        }

    private fun pick(action: () -> Unit) {
        dialog.dismiss()
        action()
    }
}

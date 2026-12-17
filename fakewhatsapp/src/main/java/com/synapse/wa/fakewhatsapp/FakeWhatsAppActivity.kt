package com.synapse.wa.fakewhatsapp

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.TextView

/**
 * Deterministic test-double Activity reproducing WhatsApp's Accessibility node tree:
 * scrollable chat list, long-press selection mode, overflow menu, and delete confirmation dialog.
 * Supports launch extras for obfuscated/missing IDs and alternate locales.
 */
class FakeWhatsAppActivity : Activity() {

    private val chats = mutableListOf(
        "Core Engineering",
        "Promo Deals",
        "+91 98200 11223",
        "Family Group",
        "VIP Betting Offers",
    )

    private var omitViewIds: Boolean = false
    private var spanishLocale: Boolean = false
    private lateinit var listView: ListView
    private lateinit var toolbar: LinearLayout
    private lateinit var conversationContainer: LinearLayout
    private lateinit var convTitleView: TextView
    private lateinit var composeEntry: EditText
    private lateinit var sentTranscript: TextView
    private lateinit var adapter: ArrayAdapter<String>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        omitViewIds = intent?.getBooleanExtra(EXTRA_OMIT_IDS, false) ?: false
        spanishLocale = intent?.getBooleanExtra(EXTRA_SPANISH, false) ?: false

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }

        toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            visibility = View.GONE
            setBackgroundColor(Color.DKGRAY)
            setPadding(24, 20, 24, 20)
        }
        val selectionTitle = TextView(this).apply {
            text = "1"
            setTextColor(Color.WHITE)
        }
        val overflowBtn = ImageButton(this).apply {
            contentDescription = if (spanishLocale) "Más opciones" else "More options"
            if (!omitViewIds) id = R.id.menuitem_overflow
            setImageResource(android.R.drawable.ic_menu_more)
        }
        toolbar.addView(selectionTitle, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        toolbar.addView(overflowBtn)

        listView = ListView(this).apply {
            if (!omitViewIds) id = R.id.conversations_list
        }
        adapter = object : ArrayAdapter<String>(this, 0, chats) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val title = getItem(position).orEmpty()
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    if (!omitViewIds) id = R.id.contact_row_container
                    isClickable = true
                    isLongClickable = true
                    setPadding(24, 28, 24, 28)
                }
                val titleTv = TextView(context).apply {
                    if (!omitViewIds) id = R.id.conversations_row_contact_name
                    text = title
                    setTextColor(Color.WHITE)
                    textSize = 16f
                }
                row.addView(titleTv)
                row.setOnClickListener {
                    openConversation(title)
                }
                row.setOnLongClickListener {
                    enterSelectionMode(position, title, overflowBtn)
                    true
                }
                return row
            }
        }
        listView.adapter = adapter

        conversationContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(24, 24, 24, 24)
        }
        convTitleView = TextView(this).apply {
            if (!omitViewIds) id = R.id.conversation_contact_name
            setTextColor(Color.WHITE)
            textSize = 18f
        }
        sentTranscript = TextView(this).apply {
            text = "Inbound: hey coming?"
            setTextColor(Color.LTGRAY)
        }
        composeEntry = EditText(this).apply {
            if (!omitViewIds) id = R.id.entry
            hint = if (spanishLocale) "Mensaje" else "Message"
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        val sendBtn = ImageButton(this).apply {
            if (!omitViewIds) id = R.id.send
            contentDescription = if (spanishLocale) "Enviar" else "Send"
            setImageResource(android.R.drawable.ic_menu_send)
            setOnClickListener {
                val txt = composeEntry.text?.toString().orEmpty().trim()
                if (txt.isNotEmpty()) {
                    sentTranscript.append("\nYou: $txt")
                    composeEntry.setText("")
                }
            }
        }
        val backBtn = Button(this).apply {
            text = "BACK TO CHATS"
            setOnClickListener {
                conversationContainer.visibility = View.GONE
                listView.visibility = View.VISIBLE
            }
        }
        conversationContainer.addView(convTitleView)
        conversationContainer.addView(sentTranscript)
        conversationContainer.addView(composeEntry)
        conversationContainer.addView(sendBtn)
        conversationContainer.addView(backBtn)

        root.addView(toolbar, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(conversationContainer, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        intent?.getStringExtra(EXTRA_OPEN_CONVERSATION)?.let { openConversation(it) }
    }

    private fun openConversation(title: String) {
        convTitleView.text = title
        listView.visibility = View.GONE
        conversationContainer.visibility = View.VISIBLE
    }

    private fun enterSelectionMode(position: Int, title: String, overflowBtn: ImageButton) {
        toolbar.visibility = View.VISIBLE
        overflowBtn.setOnClickListener { anchor ->
            val popup = PopupMenu(this, anchor)
            val deleteLabel = if (spanishLocale) "Eliminar chat" else "Delete chat"
            popup.menu.add(deleteLabel).setOnMenuItemClickListener {
                showDeleteDialog(position, title)
                true
            }
            popup.show()
        }
    }

    private fun showDeleteDialog(position: Int, title: String) {
        val checkbox = CheckBox(this).apply {
            if (!omitViewIds) id = R.id.delete_media_checkbox
            text = if (spanishLocale) "Eliminar archivos multimedia" else "Also delete media received in this chat"
            isChecked = false
        }
        val prompt = if (spanishLocale) "¿Eliminar este chat?" else "Delete this chat?"
        val confirmText = if (spanishLocale) "Eliminar chat" else "Delete chat"
        val cancelText = if (spanishLocale) "Cancelar" else "Cancel"

        val dialog = AlertDialog.Builder(this)
            .setTitle(prompt)
            .setView(checkbox)
            .setPositiveButton(confirmText) { _, _ ->
                if (position in chats.indices) {
                    chats.removeAt(position)
                    adapter.notifyDataSetChanged()
                }
                toolbar.visibility = View.GONE
            }
            .setNegativeButton(cancelText) { _, _ ->
                toolbar.visibility = View.GONE
            }
            .create()
        dialog.show()
        val positive: Button? = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        positive?.contentDescription = confirmText
    }

    companion object {
        const val EXTRA_OMIT_IDS = "extra_omit_ids"
        const val EXTRA_SPANISH = "extra_spanish"
        const val EXTRA_OPEN_CONVERSATION = "extra_open_conversation"
    }
}

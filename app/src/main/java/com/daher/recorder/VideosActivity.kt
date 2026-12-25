package com.daher.recorder

import android.app.Activity
import android.app.AlertDialog
import android.app.RecoverableSecurityException
import android.content.IntentSender
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.InputType
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import com.daher.recorder.VideoLibrary.RenameResult

/** "My videos": every recording, with play, rename, share, delete and sorting. */
class VideosActivity : LocalizedActivity() {
    private lateinit var settings: Settings
    private lateinit var library: VideoLibrary
    private lateinit var empty: TextView
    private lateinit var accessTile: Tile
    private val loader = Background(this)
    private val adapter = Adapter()
    private var recordings = emptyList<Recording>()

    /** What to repeat after the user lets the app change a video of an earlier installation. */
    private var waitingForConsent: (() -> Unit)? = null
    private val stateListener: () -> Unit = {
        if (RecorderState.phase == RecorderState.Phase.IDLE) reload()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        library = VideoLibrary(this)

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(18f), 0, dp(14.5f))
            addView(text(getString(R.string.my_videos), 22f, Palette.TITLE), titleParams())
        }
        val orders = listOf(true, false).map { newest ->
            Tile(this, getString(if (newest) R.string.sort_newest else R.string.sort_oldest)) to newest
        }
        orders.forEach { (tile, newest) ->
            tile.isSelected = settings.newestFirst == newest
            tile.setOnClickListener {
                settings.newestFirst = newest
                orders.forEach { (other, value) -> other.isSelected = value == newest }
                reload()
            }
        }
        addTileRows(header, orders.map { it.first })
        accessTile = Tile(this, getString(R.string.show_older))
        accessTile.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                requestPermissions(arrayOf(library.permission), REQUEST_ACCESS)
            }
        }
        header.addView(accessTile, LinearLayout.LayoutParams(MATCH_PARENT, dp(47.5f)).apply {
            topMargin = dp(9f)
        })

        empty = text(getString(R.string.no_videos), 15f, Palette.NOTE).apply {
            textAlignment = View.TEXT_ALIGNMENT_CENTER
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        val list = ListView(this).apply {
            divider = null
            clipToPadding = false
            setPadding(dp(17f), 0, dp(17f), dp(20f))
            setSelector(android.R.color.transparent)
            addHeaderView(header, null, false)
            itemsCanFocus = true
            adapter = this@VideosActivity.adapter
        }
        setContentView(FrameLayout(this).apply {
            fitsSystemWindows = true
            addView(list, MATCH_PARENT, MATCH_PARENT)
            addView(empty, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        })
    }

    override fun onStart() {
        super.onStart()
        RecorderState.addListener(stateListener)
        reload()
    }

    override fun onStop() {
        RecorderState.removeListener(stateListener)
        super.onStop()
    }

    private fun reload() {
        accessTile.visibility = if (library.seesAllVideos()) View.GONE else View.VISIBLE
        val newest = settings.newestFirst
        loader.run({ library.list(newest) }) {
            recordings = it
            adapter.notifyDataSetChanged()
            empty.visibility = if (it.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    private inner class Adapter : BaseAdapter() {
        override fun getCount() = recordings.size
        override fun getItem(position: Int) = recordings[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, old: View?, parent: ViewGroup): View {
            val item = old as? Item ?: Item()
            item.show(recordings[position])
            return item
        }
    }

    private inner class Item : FrameLayout(this@VideosActivity) {
        private val row = VideoRow(this@VideosActivity, library, loader)
        private val rename = Tile(context, getString(R.string.rename))
        private val share = Tile(context, getString(R.string.share_last))
        private val delete = Tile(context, getString(R.string.delete))

        init {
            val card = this@VideosActivity.card()
            card.setPadding(dp(13f), dp(13f), dp(13f), dp(13f))
            card.addView(row, MATCH_PARENT, WRAP_CONTENT)
            val actions = LinearLayout(context)
            listOf(rename, share, delete).forEachIndexed { index, tile ->
                tile.textSize = 14f
                actions.addView(tile, LinearLayout.LayoutParams(0, dp(42f), 1f).apply {
                    if (index > 0) marginStart = dp(8f)
                })
            }
            card.addView(actions, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                topMargin = dp(11f)
            })
            addView(card, LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            setPadding(0, 0, 0, dp(12f))
        }

        private fun dp(value: Float) = this@VideosActivity.dp(value)

        fun show(recording: Recording) {
            row.show(recording)
            rename.setOnClickListener { askName(recording, recording.title) }
            share.setOnClickListener { share(recording) }
            delete.setOnClickListener { askDelete(recording) }
        }
    }

    private fun share(recording: Recording) = loader.run({ library.shareableUri(recording) }) { uri ->
        if (uri == null) toast(R.string.share_failed) else startActivity(shareIntent(uri))
    }

    private fun askName(recording: Recording, initial: String) {
        val input = EditText(this).apply {
            setText(initial)
            setSelectAllOnFocus(true)
            inputType = InputType.TYPE_CLASS_TEXT
            contentDescription = getString(R.string.rename)
        }
        val box = FrameLayout(this).apply {
            setPadding(dp(20f), dp(8f), dp(20f), 0)
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename)
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ -> rename(recording, input.text.toString()) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun rename(recording: Recording, typed: String) {
        val fileName = VideoNames.toFileName(typed)
        if (fileName == null) {
            toast(R.string.name_empty)
            askName(recording, recording.title)
            return
        }
        change(recording, { library.rename(recording, fileName) }) { result ->
            when (result) {
                RenameResult.DONE -> toast(R.string.renamed)
                RenameResult.EXISTS -> {
                    toast(R.string.name_exists)
                    askName(recording, typed)
                }
                RenameResult.FAILED -> toast(R.string.change_failed)
            }
        }
    }

    private fun askDelete(recording: Recording) {
        AlertDialog.Builder(this)
            .setTitle(R.string.delete_question)
            .setMessage(getString(R.string.delete_warning, recording.title))
            .setPositiveButton(R.string.delete) { _, _ ->
                change(recording, { library.delete(recording) }) { deleted ->
                    toast(if (deleted) R.string.deleted else R.string.change_failed)
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Runs [work] and reloads the list. If the system wants the user's consent first, asks for it. */
    private fun <T> change(recording: Recording, work: () -> T, done: (T) -> Unit) {
        loader.run({
            try {
                Result.success(work())
            } catch (e: SecurityException) {
                Log.i("VideosActivity", "Consent is needed", e)
                Result.failure(e)
            }
        }) { result ->
            result.onSuccess {
                done(it)
                reload()
            }.onFailure {
                val sender = consentFor(recording, it)
                if (sender == null) {
                    toast(R.string.change_failed)
                } else {
                    waitingForConsent = { change(recording, work, done) }
                    @Suppress("DEPRECATION")
                    startIntentSenderForResult(sender, REQUEST_CONSENT, null, 0, 0, 0)
                }
            }
        }
    }

    private fun consentFor(recording: Recording, error: Throwable): IntentSender? = when {
        recording.uri == null -> null
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ->
            MediaStore.createWriteRequest(contentResolver, listOf(recording.uri)).intentSender
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ->
            (error as? RecoverableSecurityException)?.userAction?.actionIntent?.intentSender
        else -> null
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        if (requestCode != REQUEST_CONSENT) return
        val action = waitingForConsent
        waitingForConsent = null
        if (resultCode == Activity.RESULT_OK) action?.invoke()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) = reload()

    private fun toast(text: Int) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    private companion object {
        const val REQUEST_ACCESS = 1
        const val REQUEST_CONSENT = 2
    }
}

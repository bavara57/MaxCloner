package top.niunaijun.blackboxa.view.space

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import androidx.appcompat.widget.PopupMenu
import androidx.recyclerview.widget.LinearLayoutManager
import com.afollestad.materialdialogs.MaterialDialog
import com.afollestad.materialdialogs.input.input
import top.niunaijun.blackboxa.R
import top.niunaijun.blackboxa.bean.SpaceInfo
import top.niunaijun.blackboxa.bean.SpaceOverview
import top.niunaijun.blackboxa.data.SpaceRepository
import top.niunaijun.blackboxa.databinding.ActivitySpaceManagerBinding
import top.niunaijun.blackboxa.util.DiagnosticsUi
import top.niunaijun.blackboxa.util.SpaceFilter
import top.niunaijun.blackboxa.util.inflate
import top.niunaijun.blackboxa.util.toast
import top.niunaijun.blackboxa.view.base.BaseActivity
import kotlin.concurrent.thread

/**
 * Overview of every clone space: totals (spaces, clone apps, running processes, RAM, storage),
 * search, grouping, rename, stop and delete. Returns RESULT_OK to the caller when anything
 * changed, with "openUserId" set when the user picked a space to open.
 */
class SpaceManagerActivity : BaseActivity() {

    private val binding: ActivitySpaceManagerBinding by inflate()
    private lateinit var adapter: SpaceAdapter
    private val diagnostics = DiagnosticsUi(this)

    private var overview: SpaceOverview? = null
    private var changed = false
    private var openId = -1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        initToolbar(binding.toolbarLayout.toolbar, R.string.space_manager, true)

        adapter = SpaceAdapter(
            onOpen = { openSpace(it) },
            onMore = { v, s -> showMenu(v, s) }
        )
        binding.recyclerView.layoutManager = LinearLayoutManager(this)
        binding.recyclerView.adapter = adapter
        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = render()
        })
    }

    override fun onResume() {
        super.onResume()
        load()
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_space_manager, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        when (item.itemId) {
            R.id.space_trim_idle -> trimIdle()
            R.id.space_export_log -> diagnostics.export()
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun load() {
        thread(name = "space-load") {
            val o = try {
                SpaceRepository.loadOverview(applicationContext)
            } catch (e: Throwable) {
                Log.e(TAG, "load failed: ${e.message}")
                null
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (o != null) overview = o
                render()
            }
        }
    }

    private fun render() {
        val o = overview ?: return
        fun cell(v: String, label: Int) = "$v\n${getString(label)}"
        binding.statSpaces.text = cell(o.spaces.size.toString(), R.string.stat_spaces)
        binding.statApps.text = cell(o.totalCloneApps.toString(), R.string.stat_apps)
        binding.statProcesses.text = cell("${o.runningProcesses}/${o.slotsTotal}", R.string.stat_processes)
        binding.statRam.text = cell(SpaceFilter.formatBytes(o.ramKb * 1024), R.string.stat_ram)
        binding.statStorage.text = cell(SpaceFilter.formatBytes(o.cloneStorageBytes), R.string.stat_storage)
        binding.statFree.text = cell(SpaceFilter.formatBytes(o.freeStorageBytes), R.string.stat_free)

        val filtered = SpaceFilter.filter(o.spaces, binding.etSearch.text?.toString().orEmpty())
        val rows = ArrayList<SpaceRow>()
        val groups = SpaceFilter.grouped(filtered)
        val hasNamedGroup = groups.any { it.first.isNotEmpty() }
        for ((group, list) in groups) {
            if (hasNamedGroup) {
                rows.add(SpaceRow.Header(if (group.isEmpty()) getString(R.string.space_group_none) else group))
            }
            list.forEach { rows.add(SpaceRow.Item(it)) }
        }
        adapter.submit(rows)
        binding.tvEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun openSpace(s: SpaceInfo) {
        openId = s.id
        finish()
    }

    private fun showMenu(anchor: View, s: SpaceInfo) {
        PopupMenu(this, anchor).also { pm ->
            pm.inflate(R.menu.menu_space_item)
            pm.setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    R.id.space_open -> openSpace(s)
                    R.id.space_rename -> rename(s)
                    R.id.space_group -> setGroup(s)
                    R.id.space_stop -> stopAll(s)
                    R.id.space_delete -> confirmDelete(s)
                }
                true
            }
            pm.show()
        }
    }

    private fun rename(s: SpaceInfo) {
        MaterialDialog(this).show {
            title(R.string.space_rename)
            input(prefill = s.name, hintRes = R.string.userRemark) { _, text ->
                val name = text.toString().trim()
                if (name.isNotEmpty()) {
                    SpaceRepository.rename(s.id, name)
                    changed = true
                    load()
                }
            }
            positiveButton(R.string.done)
            negativeButton(R.string.cancel)
        }
    }

    private fun setGroup(s: SpaceInfo) {
        MaterialDialog(this).show {
            title(R.string.space_group_title)
            input(prefill = s.group, hint = getString(R.string.space_group_hint), allowEmpty = true) { _, text ->
                SpaceRepository.setGroup(s.id, text.toString())
                changed = true
                load()
            }
            positiveButton(R.string.done)
            negativeButton(R.string.cancel)
        }
    }

    private fun stopAll(s: SpaceInfo) {
        thread(name = "space-stop") {
            val n = try {
                SpaceRepository.stopAllInSpace(s.id)
            } catch (e: Throwable) {
                0
            }
            runOnUiThread {
                toast(getString(R.string.space_stopped, n))
                load()
            }
        }
    }

    private fun confirmDelete(s: SpaceInfo) {
        MaterialDialog(this).show {
            title(R.string.space_delete)
            message(text = getString(R.string.space_delete_confirm, s.name, s.appCount))
            positiveButton(R.string.done) {
                thread(name = "space-delete") {
                    val ok = try {
                        SpaceRepository.deleteSpace(s.id)
                        true
                    } catch (e: Throwable) {
                        Log.e(TAG, "delete failed: ${e.message}")
                        false
                    }
                    runOnUiThread {
                        if (ok) {
                            changed = true
                            toast(R.string.space_deleted)
                        }
                        load()
                    }
                }
            }
            negativeButton(R.string.cancel)
        }
    }

    private fun trimIdle() {
        thread(name = "space-trim") {
            val n = try {
                SpaceRepository.trimIdleProcesses(IDLE_TRIM_MS)
            } catch (e: Throwable) {
                0
            }
            runOnUiThread {
                toast(if (n > 0) getString(R.string.space_trimmed, n) else getString(R.string.space_trim_none))
                load()
            }
        }
    }

    override fun finish() {
        if (changed || openId >= 0) {
            setResult(RESULT_OK, Intent().putExtra("changed", changed).putExtra("openUserId", openId))
        }
        super.finish()
    }

    companion object {
        private const val TAG = "SpaceManager"
        private const val IDLE_TRIM_MS = 30_000L

        fun intent(context: Context) = Intent(context, SpaceManagerActivity::class.java)
    }
}

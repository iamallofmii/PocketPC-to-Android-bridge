package io.github.iamallofmii.pocketpcbridge

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Typeface
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        private const val ACTION_PERMISSION = "io.github.iamallofmii.pocketpcbridge.USB_PERMISSION"
        private const val ASUS_VID = 0x0B05
        private const val REQ_PICK = 42
        private const val REQ_SAVE = 43
        private const val REQ_TREE = 44
        private const val CHUNK = 32 * 1024
    }

    private lateinit var usb: UsbManager
    private val worker = Executors.newSingleThreadExecutor()

    // Views
    private lateinit var statusView: TextView
    private lateinit var connectBtn: Button
    private lateinit var disconnectBtn: Button
    private lateinit var upBtn: Button
    private lateinit var pathView: TextView
    private lateinit var uploadBtn: Button
    private lateinit var newFolderBtn: Button
    private lateinit var refreshBtn: Button
    private lateinit var copyFolderBtn: Button
    private lateinit var progressBox: LinearLayout
    private lateinit var progressBar: ProgressBar
    private lateinit var progressText: TextView
    private lateinit var cancelBtn: Button
    private lateinit var listView: ListView
    private lateinit var emptyView: TextView
    private lateinit var logToggle: Button
    private lateinit var logScroll: ScrollView
    private lateinit var logView: TextView

    // State
    private var session: PdaSession? = null
    private var connecting = false
    private var busy = false
    @Volatile private var cancelUpload = false
    private var currentDir = "\\My Documents"
    private var entries: List<CeFile> = emptyList()
    private lateinit var adapter: ArrayAdapter<CeFile>
    private val logBuf = StringBuilder()

    private data class Pick(val uri: Uri, val name: String, val size: Long)

    /** One file to copy off the PDA. target() makes (or returns) the phone-side document. */
    private class DownItem(val pdaPath: String, val name: String, val size: Long, val target: () -> Uri)

    // Remembered across the system file pickers
    private var pendingSave: Pair<String, CeFile>? = null
    private var pendingTreeSource: String? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = intent.usbDevice()
            when (intent.action) {
                ACTION_PERMISSION -> {
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && device != null) {
                        startConnect(device)
                    } else {
                        connecting = false
                        setStatus("USB permission was denied.")
                        updateButtons()
                    }
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val s = session
                    if (s != null && device?.deviceName == s.device.deviceName) {
                        log("PDA unplugged")
                        dropSession("The PDA was unplugged.")
                    }
                }
            }
        }
    }

    // ---- Lifecycle ----------------------------------------------------------

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        usb = getSystemService(Context.USB_SERVICE) as UsbManager
        buildUi()

        val filter = IntentFilter().apply {
            addAction(ACTION_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(receiver, filter)

        setStatus("Not connected. Plug in the PDA and tap Connect.")
        updateButtons()
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) connect()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED && session == null && !connecting) connect()
    }

    override fun onDestroy() {
        unregisterReceiver(receiver)
        cancelUpload = true
        session?.close()
        worker.shutdownNow()
        super.onDestroy()
    }

    // ---- UI construction ------------------------------------------------------

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun row(vararg views: View) = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        views.forEach { addView(it, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)) }
    }

    private fun buildUi() {
        val title = TextView(this).apply {
            text = "PocketPC Bridge"
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(24, 16, 24, 0)
        }
        statusView = TextView(this).apply { textSize = 14f; setPadding(24, 4, 24, 8) }

        connectBtn = button("Connect") { connect() }
        disconnectBtn = button("Disconnect") { dropSession("Disconnected.") }

        upBtn = Button(this).apply { text = "↑ Up"; isAllCaps = false; setOnClickListener { goUp() } }
        pathView = TextView(this).apply {
            textSize = 14f
            setPadding(16, 0, 16, 0)
            setOnClickListener { showShortcuts() }
        }
        val pathRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(upBtn)
            addView(pathView, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }

        uploadBtn = button("Upload files here") { pickFiles() }
        copyFolderBtn = button("Copy folder to phone") { chooseFolderDestination(currentDir) }
        newFolderBtn = button("New folder") { newFolder() }
        refreshBtn = button("Refresh") { refresh() }

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        progressText = TextView(this).apply { textSize = 13f }
        cancelBtn = button("Cancel") { cancelUpload = true; cancelBtn.isEnabled = false }
        progressBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 8, 24, 8)
            addView(progressText)
            addView(progressBar)
            addView(cancelBtn)
            visibility = View.GONE
        }

        adapter = object : ArrayAdapter<CeFile>(this, android.R.layout.simple_list_item_2, android.R.id.text1) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent)
                val f = getItem(position)!!
                v.findViewById<TextView>(android.R.id.text1).text = (if (f.isDir) "📁  " else "📄  ") + f.name
                val date = if (f.modifiedMs > 0) SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(f.modifiedMs)) else ""
                v.findViewById<TextView>(android.R.id.text2).text =
                    if (f.isDir) "Folder" else listOf(fmtSize(f.size), date).filter { it.isNotEmpty() }.joinToString("  ·  ")
                return v
            }
        }
        listView = ListView(this).apply {
            adapter = this@MainActivity.adapter
            setOnItemClickListener { _, _, pos, _ -> onEntryTapped(entries[pos]) }
            setOnItemLongClickListener { _, _, pos, _ -> onEntryLongPressed(entries[pos]); true }
        }
        emptyView = TextView(this).apply {
            setPadding(24, 24, 24, 24)
            text = ""
        }
        listView.emptyView = emptyView

        logToggle = button("Show log") { toggleLog() }
        val shareBtn = button("Share log") { shareLog() }
        logView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setTextIsSelectable(true)
            setPadding(16, 8, 16, 8)
        }
        logScroll = ScrollView(this).apply { addView(logView); visibility = View.GONE }

        val listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(emptyView)
            addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(title)
            addView(statusView)
            addView(row(connectBtn, disconnectBtn))
            addView(pathRow)
            addView(row(uploadBtn, copyFolderBtn))
            addView(row(newFolderBtn, refreshBtn))
            addView(progressBox)
            addView(listBox, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(row(logToggle, shareBtn))
            addView(logScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 0f))
        }
        if (Build.VERSION.SDK_INT >= 30) {
            root.setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        setContentView(root)
        updatePath(null)
    }

    private fun toggleLog() {
        val show = logScroll.visibility != View.VISIBLE
        logScroll.visibility = if (show) View.VISIBLE else View.GONE
        (logScroll.layoutParams as LinearLayout.LayoutParams).weight = if (show) 0.8f else 0f
        logScroll.requestLayout()
        logToggle.text = if (show) "Hide log" else "Show log"
        if (show) logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun updateButtons() {
        val connected = session?.rapi != null
        connectBtn.isEnabled = !connected && !connecting
        disconnectBtn.isEnabled = connected || connecting
        val canAct = connected && !busy
        uploadBtn.isEnabled = canAct
        newFolderBtn.isEnabled = canAct
        refreshBtn.isEnabled = canAct
        copyFolderBtn.isEnabled = canAct
        upBtn.isEnabled = canAct && currentDir != "\\"
        listView.isEnabled = canAct
    }

    private fun setStatus(s: String) = runOnUiThread { statusView.text = s }

    private fun updatePath(free: Pair<Long, Long>?) {
        pathView.text = currentDir + (free?.let { "\n${fmtSize(it.first)} free of ${fmtSize(it.second)}" } ?: "")
    }

    // ---- Logging ----------------------------------------------------------------

    private fun log(s: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        runOnUiThread {
            logBuf.append(stamp).append("  ").append(s).append('\n')
            if (logBuf.length > 200_000) logBuf.delete(0, 50_000)
            logView.text = logBuf
            if (logScroll.visibility == View.VISIBLE) logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun shareLog() {
        try {
            val f = File(getExternalFilesDir(null) ?: filesDir, "pocketpc-bridge-log.txt")
            f.writeText(logBuf.toString())
        } catch (_: Exception) {}
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "PocketPC Bridge log")
            putExtra(Intent.EXTRA_TEXT, logBuf.toString())
        }, "Share log"))
    }

    // ---- Connecting -----------------------------------------------------------------

    private fun connect() {
        if (session != null || connecting) return
        val devices = usb.deviceList.values
        val d = devices.firstOrNull { it.vendorId == ASUS_VID && UsbRndisLink.isRndis(it) }
            ?: devices.firstOrNull { UsbRndisLink.isRndis(it) }
        if (d == null) {
            setStatus("No PDA found. Check the cable and hub, and make sure 'advanced network functionality' is ticked in ActiveSync on the PDA.")
            return
        }
        connecting = true
        updateButtons()
        if (usb.hasPermission(d)) {
            startConnect(d)
        } else {
            setStatus("Waiting for USB permission…")
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            usb.requestPermission(d, PendingIntent.getBroadcast(this, 0, Intent(ACTION_PERMISSION).setPackage(packageName), flags))
        }
    }

    private fun startConnect(d: UsbDevice) {
        val s = PdaSession(usb, d, ::log, { setStatus(it) }, { reason -> runOnUiThread { dropSession(reason) } })
        session = s
        connecting = true
        updateButtons()
        log("Connecting to ${d.productName ?: d.deviceName}")
        worker.execute {
            try {
                val info = s.connect()
                runOnUiThread {
                    connecting = false
                    if (session !== s) return@runOnUiThread
                    setStatus("Connected to ${info.name} (${info.model.replace("Asus CANNES", "ASUS MyPal A696")}, ${windowsMobileName(info.osMajor, info.osMinor)})")
                    updateButtons()
                    refresh()
                }
            } catch (e: Exception) {
                log("Connection failed: ${e.message}")
                runOnUiThread {
                    if (session === s) {
                        s.close()
                        session = null
                    }
                    connecting = false
                    setStatus("Couldn't connect: ${e.message}")
                    updateButtons()
                }
            }
        }
    }

    private fun dropSession(reason: String) {
        cancelUpload = true
        session?.close()
        session = null
        connecting = false
        busy = false
        entries = emptyList()
        adapter.clear()
        emptyView.text = ""
        progressBox.visibility = View.GONE
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setStatus(reason)
        updatePath(null)
        updateButtons()
    }

    // ---- Browsing -----------------------------------------------------------------------

    /** Run a RAPI job on the worker thread with the UI marked busy. */
    private fun rapiJob(label: String, job: (Rapi) -> Unit) {
        val r = session?.rapi ?: return
        busy = true
        updateButtons()
        worker.execute {
            try {
                job(r)
            } catch (e: Exception) {
                log("$label: ${e.message}")
                runOnUiThread { toast("$label: ${e.message}") }
            } finally {
                runOnUiThread { busy = false; updateButtons() }
            }
        }
    }

    private fun refresh() {
        val dir = currentDir
        rapiJob("Listing $dir") { r ->
            val list = r.listDir(dir)
                .filter { it.name != "." && it.name != ".." }
                .sortedWith(compareBy<CeFile> { !it.isDir }.thenBy { it.name.lowercase() })
            val free = r.diskFree(if (dir == "\\") "\\" else dir)
            runOnUiThread {
                if (dir != currentDir) return@runOnUiThread
                entries = list
                adapter.clear()
                adapter.addAll(list)
                emptyView.text = if (list.isEmpty()) "This folder is empty (or doesn't exist)." else ""
                emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                updatePath(free)
            }
        }
    }

    private fun navigate(dir: String) {
        currentDir = dir
        updatePath(null)
        refresh()
    }

    private fun goUp() {
        if (currentDir != "\\") navigate(Rapi.parent(currentDir))
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (session?.rapi != null && currentDir != "\\" && !busy) goUp() else super.onBackPressed()
    }

    private fun showShortcuts() {
        if (session?.rapi == null) return
        val places = arrayOf("\\My Documents", "\\Storage Card", "\\Program Files", "\\ (top level)")
        AlertDialog.Builder(this)
            .setTitle("Go to")
            .setItems(places) { _, i -> navigate(if (i == 3) "\\" else places[i]) }
            .show()
    }

    private fun onEntryTapped(f: CeFile) {
        if (busy) return
        if (f.isDir) { navigate(Rapi.join(currentDir, f.name)); return }
        val path = Rapi.join(currentDir, f.name)
        val isCab = f.name.lowercase().endsWith(".cab")
        val options = (listOf("Copy to phone") + (if (isCab) listOf("Install on the PDA") else emptyList()) + "Delete").toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(f.name)
            .setItems(options) { _, i ->
                when (options[i]) {
                    "Copy to phone" -> chooseFileDestination(path, f)
                    "Install on the PDA" -> install(path)
                    "Delete" -> confirmDelete(f)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun onEntryLongPressed(f: CeFile) {
        if (busy) return
        if (!f.isDir) { onEntryTapped(f); return }
        val path = Rapi.join(currentDir, f.name)
        val options = arrayOf("Open", "Copy folder to phone", "Delete")
        AlertDialog.Builder(this)
            .setTitle(f.name)
            .setItems(options) { _, i ->
                when (i) {
                    0 -> navigate(path)
                    1 -> chooseFolderDestination(path)
                    2 -> confirmDelete(f)
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ---- Copying off the PDA ------------------------------------------------------------

    private fun mimeFor(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun chooseFileDestination(path: String, f: CeFile) {
        pendingSave = path to f
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeFor(f.name)
            putExtra(Intent.EXTRA_TITLE, f.name)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_SAVE)
    }

    private fun chooseFolderDestination(pdaDir: String) {
        pendingTreeSource = pdaDir
        toast("Choose where on the phone to put the copy")
        @Suppress("DEPRECATION")
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_TREE)
    }

    private fun startFileDownload(target: Uri) {
        val (path, f) = pendingSave ?: return
        pendingSave = null
        startDownload("Copying ${f.name}", listOf(DownItem(path, f.name, f.size) { target }), f.size) {}
    }

    private fun startFolderDownload(tree: Uri) {
        val src = pendingTreeSource ?: return
        pendingTreeSource = null
        val r = session?.rapi ?: return
        val folderName = if (src == "\\") "PDA" else src.trimEnd('\\').substringAfterLast('\\')
        busy = true
        updateButtons()
        progressBox.visibility = View.VISIBLE
        progressBar.isIndeterminate = true
        progressText.text = "Looking through $src…"
        cancelBtn.isEnabled = false
        worker.execute {
            try {
                // Walk the PDA folder first so we know the total size.
                val files = ArrayList<Pair<List<String>, CeFile>>()
                val dirs = ArrayList<List<String>>()
                fun walk(dir: String, rel: List<String>) {
                    for (e in r.listDir(dir)) {
                        if (e.name == "." || e.name == "..") continue
                        if (e.isDir) { dirs += rel + e.name; walk(Rapi.join(dir, e.name), rel + e.name) }
                        else files += rel to e
                    }
                }
                walk(src, emptyList())
                val total = files.sumOf { it.second.size }
                log("Copying $src to the phone: ${files.size} files in ${dirs.size} subfolders, ${fmtSize(total)}")

                val cr = contentResolver
                val treeRoot = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
                val rootDir = DocumentsContract.createDocument(cr, treeRoot, DocumentsContract.Document.MIME_TYPE_DIR, folderName)
                    ?: throw IOException("Couldn't create the \"$folderName\" folder on the phone")
                val dirUris = HashMap<List<String>, Uri>()
                dirUris[emptyList()] = rootDir
                fun dirUri(rel: List<String>): Uri = dirUris.getOrPut(rel) {
                    DocumentsContract.createDocument(cr, dirUri(rel.dropLast(1)), DocumentsContract.Document.MIME_TYPE_DIR, rel.last())
                        ?: throw IOException("Couldn't create folder ${rel.joinToString("/")} on the phone")
                }
                dirs.forEach { dirUri(it) } // keeps empty folders too
                val items = files.map { (rel, e) ->
                    val pdaPath = Rapi.join((listOf(src.trimEnd('\\')) + rel).joinToString("\\").ifEmpty { "\\" }, e.name)
                    DownItem(pdaPath, e.name, e.size) {
                        DocumentsContract.createDocument(cr, dirUri(rel), mimeFor(e.name), e.name)
                            ?: throw IOException("Couldn't create ${e.name} on the phone")
                    }
                }
                runOnUiThread { startDownload("Copying $folderName", items, total) {} }
            } catch (e: Exception) {
                log("Folder copy failed: ${e.message}")
                runOnUiThread {
                    busy = false
                    progressBox.visibility = View.GONE
                    updateButtons()
                    toast("Folder copy failed: ${e.message}")
                }
            }
        }
    }

    private fun startDownload(title: String, items: List<DownItem>, total: Long, after: () -> Unit) {
        val r = session?.rapi ?: return
        busy = true
        cancelUpload = false
        cancelBtn.isEnabled = true
        progressBox.visibility = View.VISIBLE
        progressBar.isIndeterminate = false
        progressBar.progress = 0
        progressText.text = "$title…"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updateButtons()

        worker.execute {
            var doneBytes = 0L
            var okCount = 0
            val failures = ArrayList<String>()
            val started = System.currentTimeMillis()
            var lastUi = 0L
            var fatal: String? = null

            for ((index, item) in items.withIndex()) {
                if (cancelUpload) break
                var handle = Rapi.INVALID_HANDLE
                var target: Uri? = null
                try {
                    handle = r.openForRead(item.pdaPath)
                    target = item.target()
                    contentResolver.openOutputStream(target, "wt").use { out ->
                        if (out == null) throw IOException("Couldn't write to the phone")
                        while (!cancelUpload) {
                            val chunk = r.read(handle, CHUNK)
                            if (chunk.isEmpty()) break
                            out.write(chunk)
                            doneBytes += chunk.size
                            val now = System.currentTimeMillis()
                            if (now - lastUi > 200) {
                                lastUi = now
                                val secs = (now - started) / 1000.0
                                val rate = if (secs > 0) doneBytes / secs else 0.0
                                val frac = if (total > 0) doneBytes.toDouble() / total else 0.0
                                val eta = if (rate > 0 && total > doneBytes) " · ${fmtTime(((total - doneBytes) / rate).toLong())} left" else ""
                                runOnUiThread {
                                    progressBar.progress = (frac * 1000).toInt().coerceIn(0, 1000)
                                    progressText.text = "Copying file ${index + 1} of ${items.size}: ${item.name}\n" +
                                        "${fmtSize(doneBytes)} of ${fmtSize(total)} · ${fmtSize(rate.toLong())}/s$eta"
                                }
                            }
                        }
                    }
                    r.closeHandle(handle)
                    handle = Rapi.INVALID_HANDLE
                    if (cancelUpload) {
                        try { DocumentsContract.deleteDocument(contentResolver, target) } catch (_: Exception) {}
                        log("Cancelled; removed the partial ${item.name} from the phone")
                        break
                    }
                    okCount++
                } catch (e: RapiException) {
                    failures += "${item.name}: ${e.message}"
                    log("Couldn't copy ${item.pdaPath}: ${e.message}")
                    if (handle != Rapi.INVALID_HANDLE) try { r.closeHandle(handle) } catch (_: IOException) {}
                    target?.let { try { DocumentsContract.deleteDocument(contentResolver, it) } catch (_: Exception) {} }
                } catch (e: IOException) {
                    if (session?.rapi == null || e is NetStack.ReadTimeout || e.message?.contains("PDA") == true) {
                        fatal = e.message
                        failures += "${item.name}: ${e.message}"
                        log("Copy stopped: ${e.message}")
                        target?.let { try { DocumentsContract.deleteDocument(contentResolver, it) } catch (_: Exception) {} }
                        break
                    }
                    // Phone-side trouble (e.g. storage full): skip this file, keep going.
                    failures += "${item.name}: ${e.message}"
                    log("Couldn't save ${item.name} on the phone: ${e.message}")
                    if (handle != Rapi.INVALID_HANDLE) try { r.closeHandle(handle) } catch (_: IOException) {}
                    target?.let { try { DocumentsContract.deleteDocument(contentResolver, it) } catch (_: Exception) {} }
                } catch (e: Exception) {
                    failures += "${item.name}: ${e.message}"
                    log("Couldn't copy ${item.name}: ${e.message}")
                    if (handle != Rapi.INVALID_HANDLE) try { r.closeHandle(handle) } catch (_: IOException) {}
                }
            }

            val elapsed = (System.currentTimeMillis() - started) / 1000
            runOnUiThread {
                busy = false
                progressBox.visibility = View.GONE
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                updateButtons()
                val summary = buildString {
                    append("Copied $okCount of ${items.size} file(s) to the phone, ${fmtSize(doneBytes)} in ${fmtTime(elapsed)}.")
                    if (cancelUpload) append("\nCancelled.")
                    if (failures.isNotEmpty()) append("\n\nProblems:\n" + failures.take(15).joinToString("\n") +
                        if (failures.size > 15) "\n…and ${failures.size - 15} more" else "")
                    if (fatal != null) append("\n\nThe connection may have dropped. If so, soft-reset the PDA and reconnect.")
                }
                log(summary.replace("\n", " "))
                AlertDialog.Builder(this)
                    .setTitle(if (failures.isEmpty() && !cancelUpload) "Done" else "Copy finished")
                    .setMessage(summary)
                    .setPositiveButton("OK", null)
                    .show()
                after()
            }
        }
    }

    private fun confirmDelete(f: CeFile) {
        val path = Rapi.join(currentDir, f.name)
        AlertDialog.Builder(this)
            .setTitle("Delete ${if (f.isDir) "folder" else "file"}?")
            .setMessage("$path\n\nThis deletes it from the PDA." + if (f.isDir) " The folder must be empty." else "")
            .setPositiveButton("Delete") { _, _ ->
                rapiJob("Deleting ${f.name}") { r ->
                    if (f.isDir) r.removeDirectory(path) else r.deleteFile(path)
                    log("Deleted $path")
                    runOnUiThread { refresh() }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun newFolder() {
        val input = EditText(this).apply { inputType = InputType.TYPE_CLASS_TEXT; hint = "Folder name" }
        AlertDialog.Builder(this)
            .setTitle("New folder in $currentDir")
            .setView(input)
            .setPositiveButton("Create") { _, _ ->
                val name = sanitise(input.text.toString())
                if (name.isEmpty()) return@setPositiveButton
                val path = Rapi.join(currentDir, name)
                rapiJob("Creating $name") { r ->
                    r.createDirectory(path)
                    log("Created $path")
                    runOnUiThread { refresh() }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun install(path: String) {
        rapiJob("Installing") { r ->
            r.createProcess("wceload.exe", "\"$path\"")
            log("Started wceload.exe for $path")
            runOnUiThread {
                AlertDialog.Builder(this)
                    .setTitle("Installer started")
                    .setMessage("Follow the prompts on the PDA's screen. Windows Mobile usually deletes the .cab once it has installed it.")
                    .setPositiveButton("OK") { _, _ -> refresh() }
                    .show()
            }
        }
    }

    // ---- Uploading ------------------------------------------------------------------------

    private fun pickFiles() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
        }
        @Suppress("DEPRECATION")
        startActivityForResult(i, REQ_PICK)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_SAVE) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null && session?.rapi != null) startFileDownload(uri) else pendingSave = null
            return
        }
        if (requestCode == REQ_TREE) {
            val uri = data?.data
            if (resultCode == RESULT_OK && uri != null && session?.rapi != null) startFolderDownload(uri) else pendingTreeSource = null
            return
        }
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return
        val uris = ArrayList<Uri>()
        data.clipData?.let { cd -> for (i in 0 until cd.itemCount) uris += cd.getItemAt(i).uri }
        if (uris.isEmpty()) data.data?.let { uris += it }
        val picks = uris.map { describe(it) }
        if (picks.isNotEmpty()) preparePicks(picks)
    }

    private fun describe(uri: Uri): Pick {
        var name = "file"
        var size = -1L
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                c.getString(0)?.let { name = it }
                if (!c.isNull(1)) size = c.getLong(1)
            }
        }
        return Pick(uri, sanitise(name).ifEmpty { "file" }, size)
    }

    private fun preparePicks(picks: List<Pick>) {
        val dirNames = entries.filter { it.isDir }.map { it.name.lowercase() }.toSet()
        val fileNames = entries.filter { !it.isDir }.map { it.name.lowercase() }.toSet()
        val blocked = picks.filter { it.name.lowercase() in dirNames }
        val ok = picks - blocked.toSet()
        if (blocked.isNotEmpty()) toast("Skipping ${blocked.size} file(s) that clash with folder names")
        val clashes = ok.filter { it.name.lowercase() in fileNames }
        if (clashes.isEmpty()) { checkSpace(ok); return }
        AlertDialog.Builder(this)
            .setTitle("Replace existing files?")
            .setMessage("${clashes.size} of these already exist in $currentDir:\n\n" +
                clashes.take(8).joinToString("\n") { it.name } + if (clashes.size > 8) "\n…" else "")
            .setPositiveButton("Replace") { _, _ -> checkSpace(ok) }
            .setNeutralButton("Skip those") { _, _ -> checkSpace(ok - clashes.toSet()) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun checkSpace(picks: List<Pick>) {
        if (picks.isEmpty()) return
        val dir = currentDir
        rapiJob("Checking free space") { r ->
            val free = r.diskFree(dir)?.first
            val need = picks.sumOf { maxOf(it.size, 0L) }
            runOnUiThread {
                if (free != null && need > free) {
                    AlertDialog.Builder(this)
                        .setTitle("Not enough space?")
                        .setMessage("These files need ${fmtSize(need)}, but the PDA reports ${fmtSize(free)} free here.")
                        .setPositiveButton("Try anyway") { _, _ -> startUpload(dir, picks) }
                        .setNegativeButton("Cancel", null)
                        .show()
                } else {
                    startUpload(dir, picks)
                }
            }
        }
    }

    private fun startUpload(dir: String, picks: List<Pick>) {
        val r = session?.rapi ?: return
        busy = true
        cancelUpload = false
        cancelBtn.isEnabled = true
        progressBox.visibility = View.VISIBLE
        progressBar.progress = 0
        progressText.text = "Starting…"
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        updateButtons()

        val totalKnown = picks.all { it.size >= 0 }
        val total = picks.sumOf { maxOf(it.size, 0L) }
        worker.execute {
            var doneBytes = 0L
            var okCount = 0
            val failures = ArrayList<String>()
            val uploadedCabs = ArrayList<String>()
            val started = System.currentTimeMillis()
            var lastUi = 0L
            var fatal: String? = null

            for ((index, p) in picks.withIndex()) {
                if (cancelUpload) break
                val path = Rapi.join(dir, p.name)
                var handle = Rapi.INVALID_HANDLE
                var fileBytes = 0L
                try {
                    log("Uploading ${p.name} (${if (p.size >= 0) fmtSize(p.size) else "unknown size"}) to $path")
                    handle = r.createFile(path)
                    contentResolver.openInputStream(p.uri).use { input ->
                        if (input == null) throw IOException("Couldn't open ${p.name} on the phone")
                        val buf = ByteArray(CHUNK)
                        while (!cancelUpload) {
                            val n = input.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            r.write(handle, buf, 0, n)
                            fileBytes += n
                            doneBytes += n
                            val now = System.currentTimeMillis()
                            if (now - lastUi > 200) {
                                lastUi = now
                                val secs = (now - started) / 1000.0
                                val rate = if (secs > 0) doneBytes / secs else 0.0
                                val frac = if (totalKnown && total > 0) doneBytes.toDouble() / total else 0.0
                                val eta = if (totalKnown && rate > 0) " · ${fmtTime(((total - doneBytes) / rate).toLong())} left" else ""
                                runOnUiThread {
                                    progressBar.isIndeterminate = !totalKnown
                                    progressBar.progress = (frac * 1000).toInt()
                                    progressText.text = "File ${index + 1} of ${picks.size}: ${p.name}\n" +
                                        "${fmtSize(doneBytes)}${if (totalKnown) " of ${fmtSize(total)}" else ""} · ${fmtSize(rate.toLong())}/s$eta"
                                }
                            }
                        }
                    }
                    r.closeHandle(handle)
                    handle = Rapi.INVALID_HANDLE
                    if (cancelUpload) {
                        try { r.deleteFile(path) } catch (_: IOException) {}
                        log("Cancelled; removed the partial ${p.name}")
                        break
                    }
                    okCount++
                    if (p.name.lowercase().endsWith(".cab")) uploadedCabs += path
                    log("Finished ${p.name}: ${fmtSize(fileBytes)}")
                } catch (e: RapiException) {
                    failures += "${p.name}: ${e.message}"
                    log("Failed ${p.name}: ${e.message}")
                    if (handle != Rapi.INVALID_HANDLE) {
                        try { r.closeHandle(handle) } catch (_: IOException) {}
                        try { r.deleteFile(path) } catch (_: IOException) {}
                    }
                } catch (e: IOException) {
                    // Connection-level trouble: stop the whole batch.
                    fatal = e.message
                    failures += "${p.name}: ${e.message}"
                    log("Upload stopped: ${e.message}")
                    break
                }
            }

            val elapsed = (System.currentTimeMillis() - started) / 1000
            runOnUiThread {
                busy = false
                progressBox.visibility = View.GONE
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                updateButtons()
                val summary = buildString {
                    append("Uploaded $okCount of ${picks.size} file(s), ${fmtSize(doneBytes)} in ${fmtTime(elapsed)}.")
                    if (cancelUpload) append("\nCancelled.")
                    if (failures.isNotEmpty()) append("\n\nProblems:\n" + failures.joinToString("\n"))
                    if (fatal != null) append("\n\nThe connection may have dropped. If so, soft-reset the PDA and reconnect.")
                }
                log(summary.replace("\n", " "))
                if (session?.rapi != null) refresh()
                val dlg = AlertDialog.Builder(this).setTitle(if (failures.isEmpty() && !cancelUpload) "Done" else "Upload finished").setMessage(summary)
                if (uploadedCabs.size == 1 && !cancelUpload && session?.rapi != null) {
                    dlg.setPositiveButton("Install it now") { _, _ -> install(uploadedCabs[0]) }
                    dlg.setNegativeButton("Not now", null)
                } else {
                    dlg.setPositiveButton("OK", null)
                }
                dlg.show()
            }
        }
    }

    // ---- Helpers ----------------------------------------------------------------------------

    /** Windows Mobile's marketing name from the Windows CE version the device reports. */
    private fun windowsMobileName(major: Int, minor: Int): String = when {
        major == 4 && minor >= 20 -> "Windows Mobile 2003 (CE $major.$minor)"
        major == 5 && minor <= 1 -> "Windows Mobile 5 (CE $major.$minor)"
        major == 5 && minor == 2 -> "Windows Mobile 6.x (CE 5.2)"
        else -> "Windows CE $major.$minor"
    }

    private fun sanitise(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|\\x00-\\x1F]"), "_").trim().trimEnd('.').take(200)

    private fun fmtSize(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> "%.1f KB".format(b / 1024.0)
        b < 1024L * 1024 * 1024 -> "%.1f MB".format(b / (1024.0 * 1024))
        else -> "%.2f GB".format(b / (1024.0 * 1024 * 1024))
    }

    private fun fmtTime(secs: Long): String = if (secs < 60) "${secs}s" else "${secs / 60}m ${secs % 60}s"

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun Intent.usbDevice(): UsbDevice? =
        if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        else @Suppress("DEPRECATION") getParcelableExtra(UsbManager.EXTRA_DEVICE)
}

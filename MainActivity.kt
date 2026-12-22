package de.zielerfassung

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.util.Size
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.barcode.BarcodeScanner
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    data class Row(val bib: String, val t: Long, val src: MutableSet<String>, val ok: Boolean)

    private val rows = mutableListOf<Row>()           // nur im Main-Thread benutzt
    private lateinit var adapter: ArrayAdapter<String>
    private lateinit var status: TextView
    private lateinit var preview: PreviewView
    private lateinit var cbOcr: CheckBox
    private lateinit var cbBar: CheckBox
    private lateinit var cbQr: CheckBox
    private lateinit var startList: EditText
    private lateinit var btnGo: Button

    private val exec = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var barcodeScanner: BarcodeScanner? = null
    private var recognizer: TextRecognizer? = null
    private var running = false
    private val fmt = SimpleDateFormat("HH:mm:ss.SSS", Locale.GERMANY)
    private val tone by lazy { ToneGenerator(AudioManager.STREAM_NOTIFICATION, 80) }

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {
            if (it) startCamera() else status.text = "Kamerazugriff erforderlich."
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        status = findViewById(R.id.status)
        preview = findViewById(R.id.preview)
        cbOcr = findViewById(R.id.cbOcr)
        cbBar = findViewById(R.id.cbBar)
        cbQr = findViewById(R.id.cbQr)
        startList = findViewById(R.id.startList)
        btnGo = findViewById(R.id.btnGo)
        adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf<String>())
        findViewById<ListView>(R.id.list).adapter = adapter

        btnGo.setOnClickListener { if (running) stop() else begin() }
        findViewById<Button>(R.id.btnCsv).setOnClickListener { shareCsv() }
        findViewById<Button>(R.id.btnClr).setOnClickListener { rows.clear(); refresh() }
    }

    private fun begin() {
        if (!cbOcr.isChecked && !cbBar.isChecked && !cbQr.isChecked) {
            status.text = "Bitte mindestens eine Erfassungsart wählen."; return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA)
            == PackageManager.PERMISSION_GRANTED) startCamera()
        else permLauncher.launch(Manifest.permission.CAMERA)
    }

    private fun startCamera() {
        val formats = mutableListOf<Int>()
        if (cbQr.isChecked) formats += Barcode.FORMAT_QR_CODE
        if (cbBar.isChecked) formats += listOf(
            Barcode.FORMAT_CODE_128, Barcode.FORMAT_CODE_39, Barcode.FORMAT_CODE_93,
            Barcode.FORMAT_EAN_13, Barcode.FORMAT_EAN_8, Barcode.FORMAT_ITF,
            Barcode.FORMAT_CODABAR, Barcode.FORMAT_UPC_A, Barcode.FORMAT_UPC_E)
        barcodeScanner = if (formats.isEmpty()) null else BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(formats[0], *formats.drop(1).toIntArray()).build())
        recognizer = if (cbOcr.isChecked)
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS) else null

        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            provider = future.get()
            val prev = Preview.Builder().build().also { it.setSurfaceProvider(preview.surfaceProvider) }
            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(1280, 720))
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build().also { it.setAnalyzer(exec, ::analyze) }
            provider?.unbindAll()
            provider?.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, prev, analysis)
            running = true
            btnGo.text = "Stopp"
            listOf(cbOcr, cbBar, cbQr).forEach { it.isEnabled = false }
            status.text = "Erfassung läuft."
        }, ContextCompat.getMainExecutor(this))
    }

    private fun stop() {
        running = false
        provider?.unbindAll()
        barcodeScanner?.close(); recognizer?.close()
        barcodeScanner = null; recognizer = null
        btnGo.text = "Start"
        listOf(cbOcr, cbBar, cbQr).forEach { it.isEnabled = true }
        status.text = "Gestoppt."
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun analyze(proxy: ImageProxy) {
        val media = proxy.image
        if (media == null || !running) { proxy.close(); return }
        val t = System.currentTimeMillis()                 // Zeitstempel beim Frame-Eingang
        val rot = proxy.imageInfo.rotationDegrees
        val img = InputImage.fromMediaImage(media, rot)
        val imgH = if (rot % 180 == 0) proxy.height else proxy.width
        val tasks = mutableListOf<Task<*>>()

        barcodeScanner?.let { s ->
            tasks += s.process(img).addOnSuccessListener { list ->
                for (b in list) {
                    val raw = b.rawValue ?: continue
                    add(norm(raw), t, if (b.format == Barcode.FORMAT_QR_CODE) "QR" else "Barcode")
                }
            }
        }
        recognizer?.let { r ->
            tasks += r.process(img).addOnSuccessListener { text ->
                val sl = startSet()
                for (blk in text.textBlocks) for (ln in blk.lines) for (el in ln.elements) {
                    val s = el.text.trim()
                    val h = el.boundingBox?.height() ?: 0
                    // nur Ziffern, groß genug (filtert Hintergrund), bei Startliste nur bekannte Nummern
                    if (!Regex("\\d{1,5}").matches(s) || h < imgH * 0.06) continue
                    val bib = norm(s)
                    if (sl.isNotEmpty() && bib !in sl) continue
                    add(bib, t, "Nummer")
                }
            }
        }
        Tasks.whenAllComplete(tasks).addOnCompleteListener { proxy.close() }
    }

    private fun startSet(): Set<String> =
        Regex("\\d+").findAll(startList.text).map { it.value.toBigInteger().toString() }.toSet()

    // Ziffern ohne führende Nullen; sonst Muster "Bib/Nr/Startnr 101"; sonst Rohtext
    private fun norm(raw: String): String {
        val s = raw.trim()
        if (s.matches(Regex("\\d+"))) return s.toBigInteger().toString()
        Regex("(?i)(?:bib|startnr|startnummer|nr)\\D{0,3}(\\d+)").find(s)
            ?.let { return it.groupValues[1].toBigInteger().toString() }
        return s.take(40)
    }

    // Gleiche Nummer aus weiteren Quellen wird zusammengeführt, die Erstzeit bleibt
    private fun add(bib: String, t: Long, src: String) {
        val r = rows.find { it.bib == bib }
        if (r != null) { if (r.src.add(src)) refresh(); return }
        val sl = startSet()
        rows.add(Row(bib, t, mutableSetOf(src), sl.isEmpty() || bib in sl))
        tone.startTone(ToneGenerator.TONE_PROP_BEEP, 80)
        refresh()
    }

    private fun refresh() {
        adapter.clear()
        adapter.addAll(rows.mapIndexed { i, r ->
            "${i + 1}   ${r.bib}   ${fmt.format(Date(r.t))}   ${r.src.joinToString("+")}" +
                (if (r.src.size > 1) " ✓✓" else "") + (if (!r.ok) "  ⚠ prüfen" else "")
        }.reversed())
    }

    private fun shareCsv() {
        val csv = "Platz;Startnummer;Zeit;Quelle;Status\n" + rows.mapIndexed { i, r ->
            "${i + 1};${r.bib};${fmt.format(Date(r.t))};${r.src.joinToString("+")};${if (r.ok) "OK" else "pruefen"}"
        }.joinToString("\n")
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Zielerfassung")
            putExtra(Intent.EXTRA_TEXT, csv)
        }, "CSV teilen"))
    }

    override fun onDestroy() {
        super.onDestroy()
        barcodeScanner?.close(); recognizer?.close(); exec.shutdown()
    }
}

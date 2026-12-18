package com.coop.lunivaqr

import android.accessibilityservice.AccessibilityService
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Bundle
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.*

class MainActivity : Activity() {
    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val pad = (16 * resources.displayMetrics.density).toInt()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }

        col.addView(TextView(this).apply {
            text = "1. Tap below, find \"Luniva QR Helper\" and switch it ON.\n" +
                    "(Android 13+: if it is greyed out, App info > \u22EE > Allow restricted settings first.)"
        })
        col.addView(Button(this).apply {
            text = "Open Accessibility settings"
            setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        })

        col.addView(TextView(this).apply { text = "\n2. QR secret (must match the m-Passbook app)" })
        val secret = EditText(this).apply { setText(Store.secret(context)); setSingleLine() }
        col.addView(secret)

        col.addView(TextView(this).apply { text = "\n3. Opening balances, one per line: ACCOUNT,BALANCE" })
        val bal = EditText(this).apply { hint = "CS00667,5000"; minLines = 4 }
        col.addView(bal)

        col.addView(Button(this).apply {
            text = "Save settings"
            setOnClickListener {
                Store.setSecret(context, secret.text.toString())
                val n = Store.importBalances(context, bal.text.toString())
                Toast.makeText(context, "Saved. $n balances imported.", Toast.LENGTH_SHORT).show()
            }
        })
        setContentView(ScrollView(this).apply { addView(col) })
    }
}

class SaveWatcherService : AccessibilityService() {

    private data class Pending(val ac: String, val name: String, val amount: Double, val at: Long)

    private var pending: Pending? = null
    private var lastShown = ""          // ac|amount|time bucket, blocks duplicate QR
    private var lastShownAt = 0L
    private var overlay: View? = null
    private var chipView: View? = null
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private val acRegex = Regex("""\b[A-Za-z]{1,3}\d{3,}\b""")

    override fun onAccessibilityEvent(e: AccessibilityEvent) {
        if (e.packageName?.toString() != LUNIVA) return
        when (e.eventType) {
            AccessibilityEvent.TYPE_VIEW_CLICKED -> {
                val n = e.source ?: return
                if (n.text?.toString()?.trim().equals("SAVE", true)) capture(n)
            }
            AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED -> {
                // Luniva shows the toast "Data Saved for CS00667" after a successful save
                val t = e.text.joinToString(" ")
                if (t.contains("Data Saved", true)) confirm(acRegex.find(t)?.value)
            }
        }
    }

    /** Read the account / name / typed amount of the row whose SAVE was tapped. */
    private fun capture(save: AccessibilityNodeInfo) {
        var row: AccessibilityNodeInfo? = save.parent
        var depth = 0
        while (row != null && depth < 6) {
            val texts = ArrayList<String>()
            var amount: Double? = null
            collect(row, texts) { amount = it }
            val joined = texts.flatMap { it.split('\n') }.map { it.trim() }.filter { it.isNotEmpty() }
            val ac = joined.firstNotNullOfOrNull { acRegex.find(it)?.value }
            if (ac != null && amount != null) {
                val name = joined.firstOrNull { it != ac && !it.equals("SAVE", true) &&
                        !it.equals("SAVED", true) && it.toDoubleOrNull() == null && !acRegex.matches(it) } ?: ""
                if (amount!! > 0) pending = Pending(ac.uppercase(), name, amount!!, System.currentTimeMillis())
                return
            }
            row = row.parent; depth++
        }
    }

    private fun collect(n: AccessibilityNodeInfo, out: MutableList<String>, onAmount: (Double) -> Unit) {
        val isAmount = n.viewIdResourceName?.endsWith("edit_CollectorAmount") == true ||
                n.className?.toString()?.endsWith("EditText") == true
        if (isAmount) n.text?.toString()?.replace(",", "")?.trim()?.toDoubleOrNull()?.let(onAmount)
        else n.text?.toString()?.let { out.add(it) }
        for (i in 0 until n.childCount) n.getChild(i)?.let { collect(it, out, onAmount) }
    }

    private fun confirm(toastAc: String?) {
        val p = pending ?: return
        if (System.currentTimeMillis() - p.at > 4000) { pending = null; return }
        if (toastAc != null && !toastAc.equals(p.ac, true)) return
        pending = null
        val key = "${p.ac}|${p.amount}"
        if (key == lastShown && System.currentTimeMillis() - lastShownAt < 5000) return
        lastShown = key; lastShownAt = System.currentTimeMillis()
        show(p)
    }

    private fun show(p: Pending) {
        val newBal = Store.balance(this, p.ac) + p.amount
        Store.setBalance(this, p.ac, newBal)
        val now = Date()
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now)
        val txn = "T" + SimpleDateFormat("yyMMddHHmmss", Locale.US).format(now) + Store.nextCounter(this)
        val payload = Qr.build("ADD", txn, p.ac, Qr.fmt(p.amount), Qr.fmt(newBal), date, Store.secret(this))
        val last = listOf(payload, p.ac, p.name, Qr.fmt(p.amount), Qr.fmt(newBal))
        Store.saveLast(this, last)
        render(last)
    }

    /** last = [payload, account, name, amount, balance] */
    private fun render(last: List<String>) {
        dismiss(); removeChip()
        val d = resources.displayMetrics.density
        val bmp = bitmap(last[0], 720)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(Color.WHITE); setPadding((20 * d).toInt(), (16 * d).toInt(), (20 * d).toInt(), (16 * d).toInt())
            addView(TextView(context).apply { text = "Saved \u2713  ${last[1]}"; textSize = 18f; setTextColor(Color.BLACK) })
            addView(TextView(context).apply { text = last[2]; textSize = 13f; setTextColor(Color.DKGRAY) })
            addView(ImageView(context).apply { setImageBitmap(bmp) }, LinearLayout.LayoutParams((280 * d).toInt(), (280 * d).toInt()))
            addView(TextView(context).apply {
                text = "Amount ${last[3]}   Balance ${last[4]}"; textSize = 15f; setTextColor(Color.BLACK) })
            addView(Button(context).apply { text = "Close"; setOnClickListener { dismiss(); showChip() } })
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(0xAA000000.toInt())
            setOnClickListener { dismiss(); showChip() }
            addView(card, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        }
        val lp = WindowManager.LayoutParams(-1, -1, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT)
        (getSystemService(WINDOW_SERVICE) as WindowManager).addView(root, lp)
        overlay = root
    }

    /** Small "QR" tab on the screen edge: tap to reopen the last QR. Auto-hides after 2 minutes. */
    private fun showChip() {
        val last = Store.getLast(this) ?: return
        removeChip()
        val d = resources.displayMetrics.density
        val chip = TextView(this).apply {
            text = "\u25A6 QR"; textSize = 14f; setTextColor(Color.WHITE)
            setBackgroundColor(0xDD1A237E.toInt())
            setPadding((12 * d).toInt(), (10 * d).toInt(), (12 * d).toInt(), (10 * d).toInt())
            setOnClickListener { render(last) }
            setOnLongClickListener { removeChip(); true }
        }
        val lp = WindowManager.LayoutParams(-2, -2, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        (getSystemService(WINDOW_SERVICE) as WindowManager).addView(chip, lp)
        chipView = chip
        handler.postDelayed({ removeChip() }, 120_000)
    }

    private fun removeChip() {
        handler.removeCallbacksAndMessages(null)
        chipView?.let { runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } }
        chipView = null
    }

    private fun dismiss() {
        overlay?.let { runCatching { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } }
        overlay = null
    }

    private fun bitmap(text: String, size: Int): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size,
            mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 2))
        val b = Bitmap.createBitmap(size, size, Bitmap.Config.RGB_565)
        for (x in 0 until size) for (y in 0 until size) b.setPixel(x, y, if (m[x, y]) Color.BLACK else Color.WHITE)
        return b
    }

    override fun onInterrupt() { dismiss(); removeChip() }
    override fun onDestroy() { dismiss(); removeChip(); super.onDestroy() }

    companion object { const val LUNIVA = "com.aavi.avisd" }
}

object Store {
    private fun sp(c: Context) = c.getSharedPreferences("luniva_qr", Context.MODE_PRIVATE)

    fun secret(c: Context) = sp(c).getString("secret", "COOP_SECRET_2026")!!
    fun setSecret(c: Context, s: String) = sp(c).edit().putString("secret", s.trim()).apply()

    fun balance(c: Context, ac: String): Double = sp(c).getString("bal_$ac", "0")!!.toDoubleOrNull() ?: 0.0
    fun setBalance(c: Context, ac: String, v: Double) = sp(c).edit().putString("bal_$ac", v.toString()).apply()

    fun saveLast(c: Context, l: List<String>) = sp(c).edit().putString("last", l.joinToString("\u0001")).apply()
    fun getLast(c: Context): List<String>? =
        sp(c).getString("last", null)?.split("\u0001")?.takeIf { it.size == 5 }

    fun nextCounter(c: Context): Int {
        val n = sp(c).getInt("counter", 0) + 1
        sp(c).edit().putInt("counter", n).apply(); return n
    }

    /** Lines like "CS00667,5000" = opening balances. Returns number imported. */
    fun importBalances(c: Context, text: String): Int {
        var n = 0
        text.lines().forEach {
            val p = it.split(',', '\t', ' ').filter { s -> s.isNotBlank() }
            if (p.size >= 2 && p[1].replace(",", "").toDoubleOrNull() != null) {
                setBalance(c, p[0].trim().uppercase(), p[1].toDouble()); n++
            }
        }
        return n
    }
}

object Qr {
    fun fmt(v: Double) = if (v == Math.rint(v)) v.toLong().toString() else String.format("%.2f", v)

    /** Same rule as the m-Passbook app: sha256("TYPE|TXN|AC|AMT|BAL|DATE|SECRET") */
    fun build(type: String, txn: String, ac: String, amt: String, bal: String, date: String, secret: String): String {
        val raw = "$type|$txn|$ac|$amt|$bal|$date|$secret"
        val h = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return "LUNIVA|$type|$txn|$ac|$amt|$bal|$date|$h"
    }
}

package com.minhthai.floatclock

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/** Chọn các app mà khi đang mở thì đồng hồ nổi tự ẩn (ví dụ game). */
class AppPickerActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var grantBtn: Button
    private val pkgs = ArrayList<String>()
    private val labels = ArrayList<String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        title = "Ẩn đồng hồ theo app"

        val ta = theme.obtainStyledAttributes(intArrayOf(android.R.attr.textColorPrimary))
        val textColor = ta.getColor(0, 0xFF888888.toInt())
        ta.recycle()
        val pad = (16 * resources.displayMetrics.density).toInt()

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val b = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(pad, b.top + pad, pad, b.bottom + pad)
            insets
        }

        root.addView(TextView(this).apply {
            text = "Ẩn đồng hồ theo app"
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        root.addView(TextView(this).apply {
            text = "Tích chọn app nào thì khi mở app đó đồng hồ tự ẩn, thoát ra là hiện lại."
            setTextColor(textColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, pad / 4, 0, pad / 2)
        })

        grantBtn = Button(this).apply {
            text = "Cấp quyền \"Truy cập mức sử dụng\" (bắt buộc)"
            setOnClickListener {
                runCatching { startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)) }
            }
        }
        root.addView(grantBtn)

        val list = ListView(this).apply { choiceMode = ListView.CHOICE_MODE_MULTIPLE }
        root.addView(list, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)

        loadApps()
        list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_multiple_choice, labels)
        val saved = prefs.sp.getStringSet("hide_apps", emptySet()) ?: emptySet()
        pkgs.forEachIndexed { i, p -> list.setItemChecked(i, p in saved) }
        list.setOnItemClickListener { _, _, pos, _ ->
            val set = HashSet(prefs.sp.getStringSet("hide_apps", emptySet()) ?: emptySet())
            if (list.isItemChecked(pos)) set.add(pkgs[pos]) else set.remove(pkgs[pos])
            prefs.sp.edit().putStringSet("hide_apps", set).apply()
        }
    }

    override fun onResume() {
        super.onResume()
        grantBtn.visibility = if (hasUsageAccess()) View.GONE else View.VISIBLE
    }

    private fun loadApps() {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val items = pm.queryIntentActivities(intent, 0)
            .filter { it.activityInfo.packageName != packageName }
            .map { it.activityInfo.packageName to it.loadLabel(pm).toString() }
            .distinctBy { it.first }
            .sortedBy { it.second.lowercase() }
        for ((p, l) in items) {
            pkgs.add(p)
            labels.add(l)
        }
    }

    private fun hasUsageAccess(): Boolean = runCatching {
        val ops = getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
        @Suppress("DEPRECATION")
        val mode = ops.checkOpNoThrow(
            android.app.AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), packageName
        )
        mode == android.app.AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)
}
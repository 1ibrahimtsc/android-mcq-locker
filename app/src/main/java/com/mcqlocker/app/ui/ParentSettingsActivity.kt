package com.mcqlocker.app.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mcqlocker.app.data.LockerRepository
import com.mcqlocker.app.databinding.ActivityParentSettingsBinding
import com.mcqlocker.app.databinding.ItemAppSelectBinding
import com.mcqlocker.app.model.Question
import com.mcqlocker.app.service.MonitorForegroundService
import com.mcqlocker.app.service.SettingsLockPolicy

class ParentSettingsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityParentSettingsBinding
    private lateinit var repository: LockerRepository

    private val allInstalledApps = mutableListOf<AppEntry>()
    private val selectedLockedPackages = mutableSetOf<String>()
    private lateinit var appAdapter: AppSelectAdapter

    private val jsonFilePickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri == null) return@registerForActivityResult
        try {
            val content = contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)
                ?.use { it.readText() } ?: return@registerForActivityResult
            val (imported, skipped) = repository.importQuestionsFromJson(content)
            refreshQuestionBankInfo()
            Toast.makeText(
                this,
                "✅ $imported টি প্রশ্ন ইমপোর্ট হয়েছে (বাদ পড়েছে: $skipped টি)",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Toast.makeText(this, "❌ JSON ফাইল পড়া যায়নি: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    data class AppEntry(
        val label: String,
        val packageName: String,
        val icon: Drawable
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityParentSettingsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        title = "⚙️ অভিভাবক সেটিংস"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        repository = LockerRepository.getInstance(this)
        selectedLockedPackages.addAll(repository.getLockedPackages())

        loadConfigToUi()
        setupControls()
        setupAppList()
        refreshQuestionBankInfo()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun loadConfigToUi() {
        val c = repository.getConfig()
        binding.switchLockerEnabled.isChecked = c.lockerEnabled
        binding.switchBlockYtDownload.isChecked = c.blockYoutubeDownload
        binding.switchProtectSettings.isChecked = c.protectSettings
        binding.switchAllowStudy.isChecked = c.allowStudyMode

        binding.etQuizSize.setText(c.quizSize.toString())
        binding.etPassPercent.setText(c.passPercent.toString())
        binding.etUnlockMinutes.setText(c.unlockMinutes.toString())
        binding.etParentPin.setText(c.parentPin)
        binding.etExamProfileId.setText(repository.getEffectiveExamProfileId())

        if (c.masteryStreakThreshold >= 5) {
            binding.rbStreak5.isChecked = true
        } else {
            binding.rbStreak4.isChecked = true
        }
    }

    private fun setupControls() {
        binding.btnOpenParentDashboard.setOnClickListener {
            startActivity(Intent(this, ParentDashboardActivity::class.java))
        }

        binding.switchLockerEnabled.setOnCheckedChangeListener { _, checked ->
            val updated = repository.getConfig().copy(lockerEnabled = checked)
            repository.saveConfig(updated)
            MonitorForegroundService.startOrUpdate(this)
        }

        binding.switchBlockYtDownload.setOnCheckedChangeListener { _, checked ->
            val updated = repository.getConfig().copy(blockYoutubeDownload = checked)
            repository.saveConfig(updated)
        }

        binding.switchProtectSettings.setOnCheckedChangeListener { _, checked ->
            val updated = repository.getConfig().copy(protectSettings = checked)
            repository.saveConfig(updated)
        }

        binding.switchAllowStudy.setOnCheckedChangeListener { _, checked ->
            val updated = repository.getConfig().copy(allowStudyMode = checked)
            repository.saveConfig(updated)
        }

        binding.btnForceLockNow.setOnClickListener {
            repository.forceLockNow()
            MonitorForegroundService.cancelRelockAlarm(this)
            MonitorForegroundService.startOrUpdate(this)
            Toast.makeText(this, "🔒 সব নির্বাচিত অ্যাপ এখনই লক করা হয়েছে!", Toast.LENGTH_SHORT).show()
        }

        binding.btnSaveRules.setOnClickListener {
            saveRulesFromInputs()
        }

        binding.btnAddQuestion.setOnClickListener {
            showAddQuestionDialog()
        }

        binding.btnImportJson.setOnClickListener {
            showImportJsonChoiceDialog()
        }

        binding.btnResetProgress.setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("♻️ ইতিহাস রিসেট করবেন?")
                .setMessage("সব প্রশ্নের মাস্টারি (১ মাসের কুলডাউন), ভুলের তালিকা ও কুইজের ইতিহাস মুছে যাবে। প্রশ্ন ব্যাংক ঠিক থাকবে।")
                .setPositiveButton("হ্যাঁ, রিসেট করুন") { _, _ ->
                    repository.resetLearningProgress()
                    refreshQuestionBankInfo()
                    Toast.makeText(this, "✅ শেখার ইতিহাস রিসেট হয়েছে", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("বাতিল", null)
                .show()
        }
    }

    private fun saveRulesFromInputs() {
        val quizSize = binding.etQuizSize.text.toString().toIntOrNull()?.coerceIn(3, 50) ?: 10
        val passPercent = binding.etPassPercent.text.toString().toIntOrNull()?.coerceIn(40, 100) ?: 80
        val unlockMinutes = binding.etUnlockMinutes.text.toString().toIntOrNull()?.coerceIn(1, 240) ?: 30
        val streakThreshold = if (binding.rbStreak5.isChecked) 5 else 4
        val pin = binding.etParentPin.text.toString().trim()
        val profileId = binding.etExamProfileId.text.toString().trim()

        if (pin.length < 4) {
            Toast.makeText(this, "পিন কমপক্ষে ৪ সংখ্যার হতে হবে", Toast.LENGTH_SHORT).show()
            return
        }

        val previousProfileId = repository.getEffectiveExamProfileId()
        val updated = repository.getConfig().copy(
            quizSize = quizSize,
            passPercent = passPercent,
            unlockMinutes = unlockMinutes,
            masteryStreakThreshold = streakThreshold,
            parentPin = pin,
            examProfileId = profileId.ifEmpty { null }
        )
        repository.saveConfig(updated)
        // Clear pending quiz sessions if rules or profile changed
        repository.saveActiveSession(null)
        if (repository.getEffectiveExamProfileId() != previousProfileId) {
            repository.saveRemoteActiveSession(null)
        }
        MonitorForegroundService.startOrUpdate(this)

        Toast.makeText(
            this,
            "✅ সংরক্ষিত: ${quizSize}টি প্রশ্ন · ${passPercent}% পাস · ${unlockMinutes} মিনিট · পরপর ${streakThreshold} বার = ১ মাস",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun refreshQuestionBankInfo() {
        val bundled = repository.getBundledQuestions().size
        val custom = repository.getCustomQuestions().size
        val now = System.currentTimeMillis()
        val mastered = repository.getQuestionStats().values.count { it.isMuted(now) }
        val retry = repository.getRetryQueue().size

        binding.tvQuestionBankInfo.text =
            "মোট প্রশ্ন: ${bundled + custom}টি (বিল্ট-ইন: $bundled, কাস্টম: $custom)\n" +
                "১ মাসের জন্য মাস্টার্ড: ${mastered}টি · ভুল (পুনরায় আসবে): ${retry}টি"
    }

    private fun showAddQuestionDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(40, 20, 40, 10)
        }

        val subjects = listOf("math (গণিত)", "en (English)", "bn (বাংলা)", "sci (বিজ্ঞান)")
        val subjectCodes = listOf("math", "en", "bn", "sci")
        val spSubject = Spinner(this).apply {
            adapter = ArrayAdapter(this@ParentSettingsActivity, android.R.layout.simple_spinner_dropdown_item, subjects)
        }
        val etQ = EditText(this).apply { hint = "প্রশ্ন লিখুন" }
        val etOpt1 = EditText(this).apply { hint = "অপশন ১" }
        val etOpt2 = EditText(this).apply { hint = "অপশন ২" }
        val etOpt3 = EditText(this).apply { hint = "অপশন ৩" }
        val etOpt4 = EditText(this).apply { hint = "অপশন ৪" }
        val spCorrect = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@ParentSettingsActivity,
                android.R.layout.simple_spinner_dropdown_item,
                listOf("সঠিক উত্তর: অপশন ১", "সঠিক উত্তর: অপশন ২", "সঠিক উত্তর: অপশন ৩", "সঠিক উত্তর: অপশন ৪")
            )
        }
        val etExp = EditText(this).apply { hint = "ব্যাখ্যা (ঐচ্ছিক)" }

        listOf(spSubject, etQ, etOpt1, etOpt2, etOpt3, etOpt4, spCorrect, etExp).forEach {
            container.addView(it)
        }

        val scroll = android.widget.ScrollView(this).apply { addView(container) }

        AlertDialog.Builder(this)
            .setTitle("➕ নতুন MCQ প্রশ্ন যোগ করুন")
            .setView(scroll)
            .setPositiveButton("যোগ করুন") { _, _ ->
                val qText = etQ.text.toString().trim()
                val opts = listOf(etOpt1, etOpt2, etOpt3, etOpt4)
                    .map { it.text.toString().trim() }
                    .filter { it.isNotEmpty() }
                val ans = spCorrect.selectedItemPosition

                if (qText.isEmpty() || opts.size < 2 || ans !in opts.indices) {
                    Toast.makeText(this, "প্রশ্ন ও কমপক্ষে ২টি অপশন সঠিকভাবে লিখুন", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }

                repository.addSingleCustomQuestion(
                    Question(
                        id = "",
                        subject = subjectCodes[spSubject.selectedItemPosition],
                        q = qText,
                        options = opts,
                        answer = ans,
                        explanation = etExp.text.toString().trim()
                    )
                )
                refreshQuestionBankInfo()
                Toast.makeText(this, "✅ প্রশ্ন যোগ হয়েছে!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun showImportJsonChoiceDialog() {
        AlertDialog.Builder(this)
            .setTitle("📥 JSON প্রশ্ন ইমপোর্ট")
            .setMessage("mcq-browser-locker ফরম্যাটের JSON ফাইল নির্বাচন করুন অথবা সরাসরি JSON পেস্ট করুন।")
            .setPositiveButton("📁 .json ফাইল বেছে নিন") { _, _ ->
                jsonFilePickerLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            }
            .setNeutralButton("📋 JSON পেস্ট করুন") { _, _ ->
                showPasteJsonDialog()
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun showPasteJsonDialog() {
        val et = EditText(this).apply {
            hint = """[{"subject":"math","q":"5 + 7 = ?","options":["10","12","13","14"],"answer":1,"explanation":"5 + 7 = 12"}]"""
            minLines = 6
            setPadding(36, 24, 36, 24)
        }
        AlertDialog.Builder(this)
            .setTitle("📋 JSON পেস্ট করুন")
            .setView(et)
            .setPositiveButton("ইমপোর্ট করুন") { _, _ ->
                try {
                    val (imported, skipped) = repository.importQuestionsFromJson(et.text.toString())
                    refreshQuestionBankInfo()
                    Toast.makeText(
                        this,
                        "✅ $imported টি প্রশ্ন ইমপোর্ট হয়েছে (বাদ: $skipped টি)",
                        Toast.LENGTH_LONG
                    ).show()
                } catch (e: Exception) {
                    Toast.makeText(this, "❌ ভুল JSON ফরম্যাট: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    private fun setupAppList() {
        appAdapter = AppSelectAdapter(selectedLockedPackages) { pkg, checked ->
            if (checked) selectedLockedPackages.add(pkg) else selectedLockedPackages.remove(pkg)
            repository.saveLockedPackages(selectedLockedPackages)
            updateLockedCountLabel()
        }
        binding.rvInstalledApps.layoutManager = LinearLayoutManager(this)
        binding.rvInstalledApps.adapter = appAdapter

        loadLaunchableApps()

        binding.etSearchApp.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterApps(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) = Unit
        })
    }

    private fun loadLaunchableApps() {
        val pm = packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL)
        val seenPkg = HashSet<String>()
        allInstalledApps.clear()

        for (ri in resolveInfos) {
            val pkg = ri.activityInfo?.packageName ?: continue
            if (pkg == packageName || SettingsLockPolicy.isSettingsPackage(pkg) || !seenPkg.add(pkg)) continue
            val label = ri.loadLabel(pm)?.toString() ?: pkg
            val icon = ri.loadIcon(pm)
            allInstalledApps.add(AppEntry(label, pkg, icon))
        }

        // Put currently locked apps at the top, then sort alphabetically
        allInstalledApps.sortWith(
            compareByDescending<AppEntry> { it.packageName in selectedLockedPackages }
                .thenBy { it.label.lowercase() }
        )

        filterApps("")
        updateLockedCountLabel()
    }

    private fun filterApps(query: String) {
        val q = query.trim().lowercase()
        val filtered = if (q.isEmpty()) {
            allInstalledApps
        } else {
            allInstalledApps.filter {
                it.label.lowercase().contains(q) || it.packageName.lowercase().contains(q)
            }
        }
        appAdapter.submitList(filtered)
    }

    private fun updateLockedCountLabel() {
        val installedSet = allInstalledApps.map { it.packageName }.toSet()
        val activeLockedOnDevice = selectedLockedPackages.count { it in installedSet }
        binding.tvLockedCount.text =
            "এই ফোনে লক করা অ্যাপ: ${activeLockedOnDevice}টি (Android Settings সবসময় অভিভাবক পিনে এবং ডাউনলোডার অ্যাপ সবসময় বন্ধ থাকে)"
    }

    private class AppSelectAdapter(
        private val lockedSet: Set<String>,
        private val onToggle: (String, Boolean) -> Unit
    ) : RecyclerView.Adapter<AppSelectAdapter.VH>() {

        private val items = mutableListOf<AppEntry>()

        fun submitList(list: List<AppEntry>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        class VH(val binding: ItemAppSelectBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemAppSelectBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val entry = items[position]
            val b = holder.binding
            b.ivAppIcon.setImageDrawable(entry.icon)
            b.tvAppName.text = entry.label
            b.tvAppPackage.text = entry.packageName

            b.cbAppLocked.setOnCheckedChangeListener(null)
            b.cbAppLocked.isChecked = entry.packageName in lockedSet
            b.cbAppLocked.setOnCheckedChangeListener { _, isChecked ->
                onToggle(entry.packageName, isChecked)
            }
            b.root.setOnClickListener {
                b.cbAppLocked.isChecked = !b.cbAppLocked.isChecked
            }
        }
    }
}

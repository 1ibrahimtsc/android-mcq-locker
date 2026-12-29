package com.mcqlocker.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mcqlocker.app.R
import com.mcqlocker.app.data.LockerRepository
import com.mcqlocker.app.databinding.ActivityParentDashboardBinding
import com.mcqlocker.app.databinding.ItemParentChapterBinding
import com.mcqlocker.app.supabase.ChapterDto
import com.mcqlocker.app.supabase.LockerAppDto
import com.mcqlocker.app.supabase.ParentDashboardHelper
import com.mcqlocker.app.supabase.ParentDashboardManager
import com.mcqlocker.app.supabase.ParentDashboardSnapshot
import com.mcqlocker.app.supabase.SchoolClassDto
import com.mcqlocker.app.supabase.StudentOverrideDto
import com.mcqlocker.app.supabase.StudentProfileDto
import com.mcqlocker.app.supabase.SubjectDto
import com.mcqlocker.app.supabase.SupabaseManager
import kotlinx.coroutines.launch

/**
 * Parent Dashboard Activity allowing parents to:
 * 1. Sign in with their Parent Supabase account (isolated from the student's locker session).
 * 2. Select any linked child (or add a new child for any class).
 * 3. Browse Class -> Subject -> Chapter and check/uncheck assigned chapters (`student_assigned_chapters`).
 * 4. Configure per-student, per-app exam overrides (`student_overrides`).
 */
class ParentDashboardActivity : AppCompatActivity() {

    private lateinit var binding: ActivityParentDashboardBinding
    private lateinit var repository: LockerRepository

    private var snapshot: ParentDashboardSnapshot? = null
    private val savedAssignedByStudent = mutableMapOf<String, Set<String>>()
    private val savedOverridesByKey = mutableMapOf<Pair<String, String>, StudentOverrideDto>()

    private var displayedStudents: List<StudentProfileDto> = emptyList()
    private var displayedClasses: List<SchoolClassDto> = emptyList()
    private var displayedSubjects: List<SubjectDto> = emptyList()
    private var displayedChapters: List<ChapterDto> = emptyList()
    private var displayedApps: List<LockerAppDto> = emptyList()

    private var selectedStudentId: String? = null
    private var selectedClassId: String? = null
    private var selectedSubjectId: String? = null
    private var selectedAppId: String? = null

    private val draftSelectedChapterIds = mutableSetOf<String>()

    private var isBindingSpinners = false

    private lateinit var chapterAdapter: ChapterCheckAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityParentDashboardBinding.inflate(layoutInflater)
        setContentView(binding.root)
        title = "👨‍👩‍👧 অভিভাবক ড্যাশবোর্ড"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        repository = LockerRepository.getInstance(this)
        ParentDashboardManager.init(this)

        chapterAdapter = ChapterCheckAdapter { chapterId, isChecked ->
            if (isChecked) {
                draftSelectedChapterIds.add(chapterId)
            } else {
                draftSelectedChapterIds.remove(chapterId)
            }
            updateAssignmentSummaryAndSubjectLabels()
        }
        binding.rvChapters.layoutManager = LinearLayoutManager(this)
        binding.rvChapters.adapter = chapterAdapter

        setupListeners()
        checkParentSessionAndLoad()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun setupListeners() {
        binding.btnParentSignIn.setOnClickListener {
            onParentSignInClicked()
        }

        binding.btnRefreshDashboard.setOnClickListener {
            loadSnapshotFromServer(preferredStudentId = selectedStudentId)
        }

        binding.btnParentSignOut.setOnClickListener {
            onParentSignOutClicked()
        }

        binding.btnAddStudent.setOnClickListener {
            showAddStudentDialog()
        }

        binding.btnCopyLinkCode.setOnClickListener {
            val student = currentStudent() ?: return@setOnClickListener
            val code = student.linkCode ?: return@setOnClickListener
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Student Link Code", code))
            Toast.makeText(this, "✅ লিংক কোড কপি হয়েছে: $code", Toast.LENGTH_SHORT).show()
        }

        binding.spinnerStudent.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isBindingSpinners) return
                val student = displayedStudents.getOrNull(position) ?: return
                if (student.id != selectedStudentId) {
                    selectStudent(student.id)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.spinnerClass.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isBindingSpinners) return
                val schoolClass = displayedClasses.getOrNull(position) ?: return
                if (schoolClass.id != selectedClassId) {
                    selectedClassId = schoolClass.id
                    selectedSubjectId = null
                    bindSubjectsForSelectedClass()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.spinnerSubject.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isBindingSpinners) return
                val subject = displayedSubjects.getOrNull(position) ?: return
                if (subject.id != selectedSubjectId) {
                    selectedSubjectId = subject.id
                    bindChaptersForSelectedSubject()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.spinnerApp.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isBindingSpinners) return
                val app = displayedApps.getOrNull(position) ?: return
                if (app.id != selectedAppId) {
                    selectedAppId = app.id
                    renderOverrideFields()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.btnSelectAllSubject.setOnClickListener {
            if (displayedChapters.isEmpty()) return@setOnClickListener
            displayedChapters.forEach { draftSelectedChapterIds.add(it.id) }
            chapterAdapter.submit(displayedChapters, draftSelectedChapterIds)
            updateAssignmentSummaryAndSubjectLabels()
        }

        binding.btnClearSubject.setOnClickListener {
            if (displayedChapters.isEmpty()) return@setOnClickListener
            displayedChapters.forEach { draftSelectedChapterIds.remove(it.id) }
            chapterAdapter.submit(displayedChapters, draftSelectedChapterIds)
            updateAssignmentSummaryAndSubjectLabels()
        }

        binding.btnClearAllChapters.setOnClickListener {
            if (draftSelectedChapterIds.isEmpty()) {
                Toast.makeText(this, "ইতিমধ্যেই ডিফল্ট (সব অধ্যায়) মোডে আছে।", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            draftSelectedChapterIds.clear()
            chapterAdapter.submit(displayedChapters, draftSelectedChapterIds)
            updateAssignmentSummaryAndSubjectLabels()
            Toast.makeText(
                this,
                "সব টিক মুছে ফেলা হয়েছে। 'সংরক্ষণ করুন' ট্যাপ করলে সব অধ্যায় থেকে প্রশ্ন আসবে।",
                Toast.LENGTH_LONG
            ).show()
        }

        binding.btnSaveChapters.setOnClickListener {
            saveCurrentStudentChapters()
        }

        binding.btnSaveOverrides.setOnClickListener {
            saveCurrentStudentOverrides()
        }

        binding.btnResetOverrides.setOnClickListener {
            resetCurrentStudentOverrides()
        }
    }

    // ---------- Parent Auth Flow ----------

    private fun checkParentSessionAndLoad() {
        if (!SupabaseManager.isConfigured()) {
            showSignedOutUi()
            showMessage("local.properties ফাইলে SUPABASE_URL এবং SUPABASE_ANON_KEY যুক্ত নেই।", isError = true)
            return
        }

        setBusy(true)
        lifecycleScope.launch {
            val signedIn = ParentDashboardManager.awaitParentSessionReady(this@ParentDashboardActivity)
            if (signedIn) {
                loadSnapshotFromServer(preferredStudentId = null)
            } else {
                setBusy(false)
                showSignedOutUi()
            }
        }
    }

    private fun onParentSignInClicked() {
        val email = binding.etParentEmail.text?.toString()?.trim().orEmpty()
        val password = binding.etParentPassword.text?.toString().orEmpty()

        if (email.isEmpty() || !email.contains("@")) {
            showMessage("অভিভাবকের সঠিক ইমেইল লিখুন।", isError = true)
            return
        }
        if (password.length < 6) {
            showMessage("পাসওয়ার্ড কমপক্ষে ৬ অক্ষরের হতে হবে।", isError = true)
            return
        }
        if (!SupabaseManager.isConfigured()) {
            showMessage("local.properties ফাইলে Supabase credentials সেট করা নেই।", isError = true)
            return
        }

        setBusy(true)
        showMessage("অভিভাবক অ্যাকাউন্ট যাচাই হচ্ছে...", isError = false)

        lifecycleScope.launch {
            val result = ParentDashboardManager.signInParent(this@ParentDashboardActivity, email, password)
            if (result.isSuccess) {
                binding.etParentPassword.setText("")
                loadSnapshotFromServer(preferredStudentId = null)
            } else {
                setBusy(false)
                showSignedOutUi()
                val err = result.exceptionOrNull()
                showMessage(
                    err?.let { ParentDashboardManager.friendlyErrorMessage(it) }
                        ?: "অভিভাবক লগইন ব্যর্থ হয়েছে।",
                    isError = true
                )
            }
        }
    }

    private fun onParentSignOutClicked() {
        setBusy(true)
        lifecycleScope.launch {
            ParentDashboardManager.signOutParent(this@ParentDashboardActivity)
            snapshot = null
            savedAssignedByStudent.clear()
            savedOverridesByKey.clear()
            draftSelectedChapterIds.clear()
            selectedStudentId = null
            selectedClassId = null
            selectedSubjectId = null
            selectedAppId = null
            setBusy(false)
            showSignedOutUi()
            showMessage("অভিভাবক অ্যাকাউন্ট থেকে সাইন আউট হয়েছে (শিক্ষার্থীর সেশন অপরিবর্তিত)।", isError = false)
        }
    }

    private fun loadSnapshotFromServer(preferredStudentId: String?) {
        setBusy(true)
        lifecycleScope.launch {
            val result = ParentDashboardManager.loadDashboardSnapshot(this@ParentDashboardActivity)
            val parentEmail = ParentDashboardManager.currentParentEmail(this@ParentDashboardActivity)
            setBusy(false)

            if (result.isFailure) {
                val err = result.exceptionOrNull()
                val msg = err?.let { ParentDashboardManager.friendlyErrorMessage(it) }
                    ?: "ড্যাশবোর্ড ডেটা লোড করা যায়নি।"
                val authErr = (err?.message ?: "").lowercase().let {
                    it.contains("not a parent") || it.contains("not signed in")
                }
                if (authErr) {
                    showSignedOutUi()
                }
                showMessage(msg, isError = true)
                return@launch
            }

            val loaded = result.getOrThrow()
            snapshot = loaded
            savedAssignedByStudent.clear()
            savedAssignedByStudent.putAll(loaded.assignedByStudent)
            savedOverridesByKey.clear()
            savedOverridesByKey.putAll(loaded.overridesByStudentAndApp)

            showSignedInUi(loaded, parentEmail)
            bindSnapshotToViews(loaded, preferredStudentId)
            showMessage(
                "✅ সিঙ্ক সম্পন্ন: ${loaded.students.size} জন শিক্ষার্থী · ${loaded.classes.size}টি শ্রেণি · ${loaded.subjects.size}টি বিষয় · ${loaded.chapters.size}টি অধ্যায়",
                isError = false
            )
        }
    }

    // ---------- Binding Snapshot to UI ----------

    private fun showSignedOutUi() {
        binding.tvParentAuthBadge.text = "🔒 অভিভাবক লগইন প্রয়োজন"
        binding.tvParentAuthBadge.setBackgroundResource(R.drawable.bg_badge_wrong)
        binding.tvParentAuthBadge.setTextColor(ContextCompat.getColor(this, R.color.danger))
        binding.tvParentAccountInfo.text =
            "অভিভাবকের Supabase ইমেইল ও পাসওয়ার্ড দিয়ে লগইন করে শ্রেণি, বিষয় ও অধ্যায় নির্ধারণ করুন। এটি শিক্ষার্থীর লকার সেশন পরিবর্তন করবে না।"
        binding.parentLoginFormGroup.visibility = View.VISIBLE
        binding.parentSignedInBar.visibility = View.GONE
        binding.dashboardContentContainer.visibility = View.GONE
    }

    private fun showSignedInUi(loaded: ParentDashboardSnapshot, email: String?) {
        binding.tvParentAuthBadge.text = "✅ অভিভাবক লগইন আছে"
        binding.tvParentAuthBadge.setBackgroundResource(R.drawable.bg_badge_correct)
        binding.tvParentAuthBadge.setTextColor(ContextCompat.getColor(this, R.color.success))
        val nameLabel = loaded.parent.fullName.ifBlank { "অভিভাবক" }
        val emailLabel = email ?: loaded.parent.email.orEmpty()
        binding.tvParentAccountInfo.text = buildString {
            append("নাম: $nameLabel")
            if (emailLabel.isNotBlank()) append(" · $emailLabel")
        }
        binding.parentLoginFormGroup.visibility = View.GONE
        binding.parentSignedInBar.visibility = View.VISIBLE
        binding.dashboardContentContainer.visibility = View.VISIBLE
    }

    private fun bindSnapshotToViews(
        loaded: ParentDashboardSnapshot,
        preferredStudentId: String?
    ) {
        displayedStudents = loaded.students
        displayedClasses = loaded.classes
        displayedApps = ParentDashboardHelper.lockerAppsOnly(loaded.apps)

        val classNamesById = loaded.classes.associate { it.id to it.name }

        isBindingSpinners = true
        try {
            if (displayedStudents.isEmpty()) {
                binding.spinnerStudent.adapter = makeSpinnerAdapter(listOf("কোনো শিক্ষার্থী যুক্ত নেই"))
                binding.tvStudentMeta.text =
                    "এখনো কোনো শিক্ষার্থী যোগ করা হয়নি। উপরের '➕ নতুন শিক্ষার্থী' বাটনে ট্যাপ করে যোগ করুন।"
                binding.btnCopyLinkCode.visibility = View.GONE
                binding.cardChapterAssignment.visibility = View.GONE
                binding.cardStudentOverrides.visibility = View.GONE
                return
            }

            binding.cardChapterAssignment.visibility = View.VISIBLE
            binding.cardStudentOverrides.visibility = View.VISIBLE

            val studentLabels = displayedStudents.map { st ->
                val cls = st.classId?.let { classNamesById[it] } ?: "শ্রেণি অনির্ধারিত"
                "${st.fullName} ($cls)"
            }
            binding.spinnerStudent.adapter = makeSpinnerAdapter(studentLabels)

            val targetStudentId = preferredStudentId
                ?.takeIf { id -> displayedStudents.any { it.id == id } }
                ?: selectedStudentId?.takeIf { id -> displayedStudents.any { it.id == id } }
                ?: displayedStudents.first().id

            val studentIdx = displayedStudents.indexOfFirst { it.id == targetStudentId }.coerceAtLeast(0)
            binding.spinnerStudent.setSelection(studentIdx, false)

            // Bind Apps spinner
            val appLabels = displayedApps.map { app ->
                when (app.code) {
                    SupabaseManager.APP_CODE_ANDROID_LOCKER -> "📱 ${app.name}"
                    "chrome_locker" -> "🌐 ${app.name}"
                    else -> app.name
                }
            }
            binding.spinnerApp.adapter = makeSpinnerAdapter(appLabels)
            if (displayedApps.isNotEmpty()) {
                val appIdx = displayedApps.indexOfFirst { it.id == selectedAppId }.let {
                    if (it >= 0) it else 0
                }
                selectedAppId = displayedApps[appIdx].id
                binding.spinnerApp.setSelection(appIdx, false)
            }
        } finally {
            isBindingSpinners = false
        }

        val effectiveStudentId = preferredStudentId
            ?.takeIf { id -> displayedStudents.any { it.id == id } }
            ?: selectedStudentId?.takeIf { id -> displayedStudents.any { it.id == id } }
            ?: displayedStudents.first().id

        selectStudent(effectiveStudentId)
    }

    private fun selectStudent(studentId: String) {
        val loaded = snapshot ?: return
        val student = displayedStudents.firstOrNull { it.id == studentId } ?: return
        selectedStudentId = student.id

        // Load draft chapter ticks for this student
        draftSelectedChapterIds.clear()
        draftSelectedChapterIds.addAll(savedAssignedByStudent[student.id].orEmpty())

        // Student metadata + optional link code copy button
        val enrolledClassName = student.classId?.let { cid ->
            loaded.classes.firstOrNull { it.id == cid }?.name
        } ?: "শ্রেণি অনির্ধারিত"
        val linkStatus = if (!student.authUserId.isNullOrBlank()) {
            "✅ শিক্ষার্থীর ফোনে যুক্ত আছে"
        } else {
            "⚠️ এখনো লগইন/লিংক করা হয়নি"
        }

        binding.tvStudentMeta.text = buildString {
            appendLine("শ্রেণি: $enrolledClassName · কোড: ${student.rollOrCode.ifBlank { "-" }}")
            append("অবস্থা: $linkStatus")
            if (student.authUserId.isNullOrBlank() && !student.linkCode.isNullOrBlank()) {
                append("\nলিংক কোড: ${student.linkCode}")
            }
        }
        binding.btnCopyLinkCode.visibility =
            if (student.authUserId.isNullOrBlank() && !student.linkCode.isNullOrBlank()) {
                View.VISIBLE
            } else {
                View.GONE
            }

        // Default class dropdown to student's enrolled class
        selectedClassId = student.classId
            ?.takeIf { cid -> displayedClasses.any { it.id == cid } }
            ?: displayedClasses.firstOrNull()?.id

        isBindingSpinners = true
        try {
            val classLabels = displayedClasses.map { cls ->
                if (cls.id == student.classId) "${cls.name} (নিজ শ্রেণি)" else cls.name
            }
            binding.spinnerClass.adapter = makeSpinnerAdapter(classLabels)
            val classIdx = displayedClasses.indexOfFirst { it.id == selectedClassId }.coerceAtLeast(0)
            if (displayedClasses.isNotEmpty()) {
                binding.spinnerClass.setSelection(classIdx, false)
            }
        } finally {
            isBindingSpinners = false
        }

        selectedSubjectId = null
        bindSubjectsForSelectedClass()
        renderOverrideFields()
    }

    private fun bindSubjectsForSelectedClass() {
        val loaded = snapshot ?: return
        val classId = selectedClassId
        displayedSubjects = if (classId != null) {
            loaded.subjects.filter { it.classId == classId }
        } else {
            emptyList()
        }

        val countsBySubject = ParentDashboardHelper.countSelectedBySubject(
            draftSelectedChapterIds,
            loaded.chapters
        )
        val totalChaptersBySubject = loaded.chapters.groupingBy { it.subjectId }.eachCount()

        isBindingSpinners = true
        try {
            if (displayedSubjects.isEmpty()) {
                binding.spinnerSubject.adapter = makeSpinnerAdapter(listOf("এই শ্রেণিতে কোনো বিষয় নেই"))
                selectedSubjectId = null
            } else {
                val subjectLabels = displayedSubjects.map { sub ->
                    val ticked = countsBySubject[sub.id] ?: 0
                    val total = totalChaptersBySubject[sub.id] ?: 0
                    if (ticked > 0) "${sub.name} ($ticked/$total টি)" else "${sub.name} (০/$total)"
                }
                binding.spinnerSubject.adapter = makeSpinnerAdapter(subjectLabels)

                val targetIdx = displayedSubjects.indexOfFirst { it.id == selectedSubjectId }.let {
                    if (it >= 0) it else 0
                }
                selectedSubjectId = displayedSubjects[targetIdx].id
                binding.spinnerSubject.setSelection(targetIdx, false)
            }
        } finally {
            isBindingSpinners = false
        }

        bindChaptersForSelectedSubject()
        updateAssignmentSummaryBannerOnly()
    }

    private fun bindChaptersForSelectedSubject() {
        val loaded = snapshot ?: return
        val subId = selectedSubjectId
        displayedChapters = if (subId != null) {
            loaded.chapters.filter { it.subjectId == subId }
        } else {
            emptyList()
        }

        if (displayedChapters.isEmpty()) {
            binding.tvNoChapters.visibility = View.VISIBLE
            binding.rvChapters.visibility = View.GONE
        } else {
            binding.tvNoChapters.visibility = View.GONE
            binding.rvChapters.visibility = View.VISIBLE
        }
        chapterAdapter.submit(displayedChapters, draftSelectedChapterIds)
        updateChapterListHeader()
    }

    private fun updateAssignmentSummaryAndSubjectLabels() {
        updateAssignmentSummaryBannerOnly()
        updateChapterListHeader()
        refreshSubjectSpinnerLabelsInPlace()
    }

    private fun updateAssignmentSummaryBannerOnly() {
        val loaded = snapshot ?: return
        val student = currentStudent() ?: return
        val enrolledClassName = student.classId?.let { cid ->
            loaded.classes.firstOrNull { it.id == cid }?.name
        } ?: "এই শ্রেণি"

        binding.tvAssignmentSummary.text = ParentDashboardHelper.buildSelectionSummaryText(
            enrolledClassName = enrolledClassName,
            selectedChapterIds = draftSelectedChapterIds,
            chapters = loaded.chapters
        )

        if (draftSelectedChapterIds.isEmpty()) {
            binding.tvAssignmentSummary.setBackgroundResource(R.drawable.bg_badge_correct)
            binding.tvAssignmentSummary.setTextColor(ContextCompat.getColor(this, R.color.success))
        } else {
            binding.tvAssignmentSummary.setBackgroundResource(R.drawable.bg_badge_mastered)
            binding.tvAssignmentSummary.setTextColor(ContextCompat.getColor(this, R.color.warning))
        }
    }

    private fun updateChapterListHeader() {
        val studentId = selectedStudentId ?: return
        val saved = savedAssignedByStudent[studentId].orEmpty()
        val hasUnsaved = draftSelectedChapterIds != saved
        val inCurrentSubject = displayedChapters.count { it.id in draftSelectedChapterIds }
        binding.tvChapterListHeader.text = buildString {
            append("৩. অধ্যায় তালিকা (এই বিষয়ে $inCurrentSubject/${displayedChapters.size}টি টিক দেওয়া)")
            if (hasUnsaved) append(" · সংরক্ষণ বাকি*")
        }
    }

    private fun refreshSubjectSpinnerLabelsInPlace() {
        val loaded = snapshot ?: return
        if (displayedSubjects.isEmpty()) return
        val countsBySubject = ParentDashboardHelper.countSelectedBySubject(
            draftSelectedChapterIds,
            loaded.chapters
        )
        val totalChaptersBySubject = loaded.chapters.groupingBy { it.subjectId }.eachCount()

        val subjectLabels = displayedSubjects.map { sub ->
            val ticked = countsBySubject[sub.id] ?: 0
            val total = totalChaptersBySubject[sub.id] ?: 0
            if (ticked > 0) "${sub.name} ($ticked/$total টি)" else "${sub.name} (০/$total)"
        }
        val currentPos = displayedSubjects.indexOfFirst { it.id == selectedSubjectId }.coerceAtLeast(0)
        isBindingSpinners = true
        try {
            binding.spinnerSubject.adapter = makeSpinnerAdapter(subjectLabels)
            binding.spinnerSubject.setSelection(currentPos, false)
        } finally {
            isBindingSpinners = false
        }
    }

    private fun renderOverrideFields() {
        val studentId = selectedStudentId ?: return
        val appId = selectedAppId ?: return
        val existing = savedOverridesByKey[studentId to appId]

        binding.switchStudentLockerEnabled.isChecked = existing?.isLockerEnabled ?: true
        binding.etOverridePassPercent.setText(existing?.passPercentage?.toString().orEmpty())
        binding.etOverrideUnlockMinutes.setText(existing?.unlockMinutes?.toString().orEmpty())
        binding.etOverrideDailyLimit.setText(existing?.dailyLimitMinutes?.toString().orEmpty())
    }

    // ---------- Save Actions ----------

    private fun saveCurrentStudentChapters() {
        val student = currentStudent() ?: return
        val previouslySaved = savedAssignedByStudent[student.id].orEmpty()
        val desired = draftSelectedChapterIds.toSet()

        setBusy(true)
        lifecycleScope.launch {
            val res = ParentDashboardManager.saveAssignedChapters(
                context = this@ParentDashboardActivity,
                studentId = student.id,
                previouslyActiveIds = previouslySaved,
                desiredIds = desired
            )
            setBusy(false)

            if (res.isSuccess) {
                savedAssignedByStudent[student.id] = desired
                // Clear local cached remote session so next exam reflects updated chapters
                repository.saveRemoteActiveSession(null)
                updateChapterListHeader()
                val msg = if (desired.isEmpty()) {
                    "✅ ${student.fullName}-এর জন্য ডিফল্ট মোড (সব অধ্যায়) সংরক্ষিত হয়েছে!"
                } else {
                    "✅ ${student.fullName}-এর জন্য মোট ${desired.size}টি অধ্যায় সংরক্ষিত হয়েছে!"
                }
                showMessage(msg, isError = false)
                Toast.makeText(this@ParentDashboardActivity, msg, Toast.LENGTH_LONG).show()
            } else {
                val err = res.exceptionOrNull()
                val msg = err?.let { ParentDashboardManager.friendlyErrorMessage(it) }
                    ?: "অধ্যায় সংরক্ষণ করা যায়নি।"
                showMessage(msg, isError = true)
            }
        }
    }

    private fun saveCurrentStudentOverrides() {
        val student = currentStudent() ?: return
        val appId = selectedAppId ?: return

        val validation = ParentDashboardHelper.validateOverrideInput(
            passText = binding.etOverridePassPercent.text?.toString().orEmpty(),
            unlockText = binding.etOverrideUnlockMinutes.text?.toString().orEmpty(),
            dailyLimitText = binding.etOverrideDailyLimit.text?.toString().orEmpty()
        )
        if (!validation.isValid) {
            showMessage(validation.errorMessage ?: "ইনপুট সঠিক নয়।", isError = true)
            return
        }

        val lockerEnabled = binding.switchStudentLockerEnabled.isChecked

        setBusy(true)
        lifecycleScope.launch {
            val res = ParentDashboardManager.saveStudentOverride(
                context = this@ParentDashboardActivity,
                studentId = student.id,
                appId = appId,
                passPercentage = validation.passPercentage,
                unlockMinutes = validation.unlockMinutes,
                dailyLimitMinutes = validation.dailyLimitMinutes,
                isLockerEnabled = lockerEnabled
            )
            setBusy(false)

            if (res.isSuccess) {
                val savedDto = res.getOrThrow()
                savedOverridesByKey[student.id to appId] = savedDto
                val msg = "✅ ${student.fullName}-এর ব্যক্তিগত ওভাররাইড সার্ভারে সংরক্ষিত হয়েছে!"
                showMessage(msg, isError = false)
                Toast.makeText(this@ParentDashboardActivity, msg, Toast.LENGTH_SHORT).show()
            } else {
                val err = res.exceptionOrNull()
                showMessage(
                    err?.let { ParentDashboardManager.friendlyErrorMessage(it) }
                        ?: "ওভাররাইড সংরক্ষণ করা যায়নি।",
                    isError = true
                )
            }
        }
    }

    private fun resetCurrentStudentOverrides() {
        val student = currentStudent() ?: return
        val appId = selectedAppId ?: return

        setBusy(true)
        lifecycleScope.launch {
            val res = ParentDashboardManager.deleteStudentOverride(
                context = this@ParentDashboardActivity,
                studentId = student.id,
                appId = appId
            )
            setBusy(false)

            if (res.isSuccess) {
                savedOverridesByKey.remove(student.id to appId)
                renderOverrideFields()
                val msg = "✅ ${student.fullName}-এর ওভাররাইড মুছে সার্ভার ডিফল্ট চালু করা হয়েছে।"
                showMessage(msg, isError = false)
                Toast.makeText(this@ParentDashboardActivity, msg, Toast.LENGTH_SHORT).show()
            } else {
                val err = res.exceptionOrNull()
                showMessage(
                    err?.let { ParentDashboardManager.friendlyErrorMessage(it) }
                        ?: "ডিফল্ট রিসেট করা যায়নি।",
                    isError = true
                )
            }
        }
    }

    private fun showAddStudentDialog() {
        val loaded = snapshot ?: return
        if (loaded.classes.isEmpty()) {
            Toast.makeText(this, "সার্ভারে কোনো শ্রেণি পাওয়া যায়নি।", Toast.LENGTH_SHORT).show()
            return
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 12)
        }

        val etName = EditText(this).apply {
            hint = "শিক্ষার্থীর পূর্ণ নাম (যেমন: Eshal)"
            isSingleLine = true
        }
        val spClass = Spinner(this).apply {
            adapter = makeSpinnerAdapter(loaded.classes.map { it.name })
        }
        container.addView(etName)
        container.addView(spClass)

        AlertDialog.Builder(this)
            .setTitle("➕ নতুন শিক্ষার্থী যোগ করুন")
            .setMessage("নতুন শিক্ষার্থী তৈরি হলে একটি লিংক কোড পাওয়া যাবে, যা দিয়ে শিক্ষার্থীর ফোনে যুক্ত করা যাবে।")
            .setView(container)
            .setPositiveButton("যোগ করুন") { _, _ ->
                val fullName = etName.text.toString().trim()
                val pickedClass = loaded.classes.getOrNull(spClass.selectedItemPosition)
                if (fullName.isEmpty() || pickedClass == null) {
                    Toast.makeText(this, "শিক্ষার্থীর নাম ও শ্রেণি দিন।", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                setBusy(true)
                lifecycleScope.launch {
                    val res = ParentDashboardManager.addStudent(
                        context = this@ParentDashboardActivity,
                        parentId = loaded.parent.id,
                        fullName = fullName,
                        classId = pickedClass.id
                    )
                    if (res.isSuccess) {
                        val created = res.getOrThrow()
                        Toast.makeText(
                            this@ParentDashboardActivity,
                            "✅ ${created.fullName} যোগ হয়েছে!",
                            Toast.LENGTH_LONG
                        ).show()
                        loadSnapshotFromServer(preferredStudentId = created.id)
                    } else {
                        setBusy(false)
                        val err = res.exceptionOrNull()
                        showMessage(
                            err?.let { ParentDashboardManager.friendlyErrorMessage(it) }
                                ?: "নতুন শিক্ষার্থী যোগ করা যায়নি।",
                            isError = true
                        )
                    }
                }
            }
            .setNegativeButton("বাতিল", null)
            .show()
    }

    // ---------- Helpers ----------

    private fun currentStudent(): StudentProfileDto? =
        displayedStudents.firstOrNull { it.id == selectedStudentId }

    private fun makeSpinnerAdapter(labels: List<String>): ArrayAdapter<String> {
        return ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            labels
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
    }

    private fun setBusy(busy: Boolean) {
        binding.progressDashboard.visibility = if (busy) View.VISIBLE else View.GONE
        binding.btnParentSignIn.isEnabled = !busy
        binding.btnRefreshDashboard.isEnabled = !busy
        binding.btnParentSignOut.isEnabled = !busy
        binding.btnAddStudent.isEnabled = !busy
        binding.btnSaveChapters.isEnabled = !busy
        binding.btnSaveOverrides.isEnabled = !busy
        binding.btnResetOverrides.isEnabled = !busy
    }

    private fun showMessage(text: String, isError: Boolean) {
        binding.tvDashboardMessage.visibility = View.VISIBLE
        binding.tvDashboardMessage.text = text
        binding.tvDashboardMessage.setTextColor(
            ContextCompat.getColor(this, if (isError) R.color.danger else R.color.success)
        )
    }

    // ---------- Chapter Checklist RecyclerView Adapter ----------

    private class ChapterCheckAdapter(
        private val onToggle: (String, Boolean) -> Unit
    ) : RecyclerView.Adapter<ChapterCheckAdapter.VH>() {

        private val items = mutableListOf<ChapterDto>()
        private val checkedIds = mutableSetOf<String>()

        fun submit(chapters: List<ChapterDto>, selectedIds: Set<String>) {
            items.clear()
            items.addAll(chapters)
            checkedIds.clear()
            checkedIds.addAll(selectedIds)
            notifyDataSetChanged()
        }

        class VH(val binding: ItemParentChapterBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemParentChapterBinding.inflate(
                LayoutInflater.from(parent.context),
                parent,
                false
            )
            return VH(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val chapter = items[position]
            val b = holder.binding
            val isChecked = chapter.id in checkedIds

            b.tvChapterTitle.text = "${chapter.chapterNumber}. ${chapter.title}"
            b.tvChapterNumber.text = if (isChecked) {
                "✅ লকার এক্সামের জন্য নির্বাচিত"
            } else {
                "অধ্যায় ${chapter.chapterNumber}"
            }

            b.chapterRowRoot.setBackgroundResource(
                if (isChecked) R.drawable.bg_option_selected else R.drawable.bg_option_default
            )

            b.cbChapterSelected.setOnCheckedChangeListener(null)
            b.cbChapterSelected.isChecked = isChecked
            b.cbChapterSelected.setOnCheckedChangeListener { _, nowChecked ->
                if (nowChecked) checkedIds.add(chapter.id) else checkedIds.remove(chapter.id)
                b.chapterRowRoot.setBackgroundResource(
                    if (nowChecked) R.drawable.bg_option_selected else R.drawable.bg_option_default
                )
                b.tvChapterNumber.text = if (nowChecked) {
                    "✅ লকার এক্সামের জন্য নির্বাচিত"
                } else {
                    "অধ্যায় ${chapter.chapterNumber}"
                }
                onToggle(chapter.id, nowChecked)
            }

            b.chapterRowRoot.setOnClickListener {
                b.cbChapterSelected.isChecked = !b.cbChapterSelected.isChecked
            }
        }
    }
}

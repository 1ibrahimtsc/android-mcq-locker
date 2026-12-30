package com.mcqlocker.app.ui

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.mcqlocker.app.R
import com.mcqlocker.app.databinding.ActivityStudyBinding
import com.mcqlocker.app.databinding.ItemStudyCardBinding
import com.mcqlocker.app.supabase.ChapterDto
import com.mcqlocker.app.supabase.QuestionTypes
import com.mcqlocker.app.supabase.RemoteStudyQuestion
import com.mcqlocker.app.supabase.StudentStudyContext
import com.mcqlocker.app.supabase.SubjectDto
import com.mcqlocker.app.supabase.SupabaseManager
import kotlinx.coroutines.launch

/**
 * Online Study Mode powered by Supabase `study_questions(p_chapter, p_limit, p_offset)`.
 * Automatically loads the signed-in student's enrolled class, subjects, and chapters
 * (marking parent-assigned chapters with 🎯) with MCQ, True/False, Fill-in-the-Blank,
 * and Bengali explanations.
 */
class StudyActivity : AppCompatActivity() {

    companion object {
        private const val PAGE_SIZE = 50
        private const val TYPE_ALL = "all"
    }

    private lateinit var binding: ActivityStudyBinding
    private val adapter = StudyAdapter()

    private var studyContext: StudentStudyContext? = null
    private var displayedSubjects: List<SubjectDto> = emptyList()
    private var displayedChapters: List<ChapterDto> = emptyList()

    private var selectedSubjectId: String? = null
    private var selectedChapterId: String? = null
    private var selectedTypeFilter: String = TYPE_ALL

    private val loadedQuestions = mutableListOf<RemoteStudyQuestion>()
    private var nextOffset = 0
    private var hasMorePages = false
    private var isBindingSpinners = false

    private val typeFilterButtons = mutableMapOf<String, MaterialButton>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityStudyBinding.inflate(layoutInflater)
        setContentView(binding.root)
        title = "📖 পড়ার মোড"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        binding.rvStudyList.layoutManager = LinearLayoutManager(this)
        binding.rvStudyList.adapter = adapter

        buildTypeFilterChips()
        setupListeners()
    }

    override fun onResume() {
        super.onResume()
        loadStudentContextFromServer()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun setupListeners() {
        binding.btnStudyLoginSwitch.setOnClickListener {
            startActivity(Intent(this, StudentLoginActivity::class.java))
        }

        binding.spinnerStudySubject.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isBindingSpinners) return
                val subject = displayedSubjects.getOrNull(position) ?: return
                if (subject.id != selectedSubjectId) {
                    selectedSubjectId = subject.id
                    selectedChapterId = null
                    bindChaptersForSelectedSubject()
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.spinnerStudyChapter.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (isBindingSpinners) return
                val chapter = displayedChapters.getOrNull(position) ?: return
                if (chapter.id != selectedChapterId) {
                    selectedChapterId = chapter.id
                    loadQuestionsForSelectedChapter(reset = true)
                }
            }

            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        binding.btnStudyLoadMore.setOnClickListener {
            loadQuestionsForSelectedChapter(reset = false)
        }
    }

    private fun buildTypeFilterChips() {
        binding.studyTypeFilters.removeAllViews()
        typeFilterButtons.clear()

        val filters = listOf(
            TYPE_ALL to "সব ধরন",
            QuestionTypes.MCQ to "📝 MCQ",
            QuestionTypes.TRUE_FALSE to "✅ সত্য/মিথ্যা",
            QuestionTypes.FILL_BLANK to "✍️ শূন্যস্থান"
        )
        for ((key, label) in filters) {
            val btn = MaterialButton(
                this,
                null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle
            ).apply {
                text = label
                isAllCaps = false
                textSize = 12f
                insetTop = 0
                insetBottom = 0
                minimumHeight = 0
                setOnClickListener {
                    selectedTypeFilter = key
                    updateTypeChipHighlights()
                    renderFilteredQuestions()
                }
            }
            val lp = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                (36 * resources.displayMetrics.density).toInt()
            ).apply {
                marginEnd = (8 * resources.displayMetrics.density).toInt()
            }
            binding.studyTypeFilters.addView(btn, lp)
            typeFilterButtons[key] = btn
        }
        updateTypeChipHighlights()
    }

    private fun updateTypeChipHighlights() {
        val activeColor = ContextCompat.getColor(this, R.color.primary)
        val inactiveColor = ContextCompat.getColor(this, R.color.text_secondary)
        typeFilterButtons.forEach { (key, btn) ->
            btn.setTextColor(if (key == selectedTypeFilter) activeColor else inactiveColor)
        }
    }

    private fun loadStudentContextFromServer() {
        if (!SupabaseManager.isConfigured()) {
            showEmptyMessage("⚠️ Supabase কনফিগার করা নেই।")
            return
        }

        setLoading(true)
        lifecycleScope.launch {
            val signedIn = SupabaseManager.awaitSessionReady(this@StudyActivity)
            if (!signedIn) {
                setLoading(false)
                binding.tvStudyStudentBadge.text = "🔒 শিক্ষার্থী লগইন করা নেই"
                binding.studySelectorsGroup.visibility = View.GONE
                showEmptyMessage("পড়ার মোড ব্যবহার করতে উপরের 'অ্যাকাউন্ট' বাটনে ট্যাপ করে শিক্ষার্থীর ইমেইল ও পাসওয়ার্ড দিয়ে লগইন করুন।")
                return@launch
            }

            val ctxResult = SupabaseManager.loadStudentStudyContext(this@StudyActivity)
            if (ctxResult.isFailure) {
                setLoading(false)
                val err = ctxResult.exceptionOrNull()
                binding.tvStudyStudentBadge.text = "⚠️ শিক্ষার্থী প্রোফাইল পাওয়া যায়নি"
                binding.studySelectorsGroup.visibility = View.GONE
                showEmptyMessage(
                    err?.let { SupabaseManager.friendlyErrorMessage(it) }
                        ?: "শিক্ষার্থীর তথ্য লোড করা যায়নি।"
                )
                return@launch
            }

            val ctx = ctxResult.getOrThrow()
            val studentChanged = studyContext?.student?.id != ctx.student.id
            studyContext = ctx

            val assignedCount = ctx.assignedChapterIds.size
            binding.tvStudyStudentBadge.text = buildString {
                append("🎓 ${ctx.student.fullName} · ${ctx.className}")
                if (assignedCount > 0) append(" (🎯 ${assignedCount} অধ্যায় নির্ধারিত)")
            }

            if (ctx.subjects.isEmpty()) {
                setLoading(false)
                binding.studySelectorsGroup.visibility = View.GONE
                showEmptyMessage("${ctx.className}-এর জন্য এখনো কোনো বিষয় যুক্ত করা হয়নি।")
                return@launch
            }

            binding.studySelectorsGroup.visibility = View.VISIBLE
            displayedSubjects = ctx.subjects

            if (studentChanged || displayedSubjects.none { it.id == selectedSubjectId }) {
                // Prefer the first subject that has parent-assigned chapters, otherwise first subject
                val preferredSubId = ctx.chapters
                    .firstOrNull { it.id in ctx.assignedChapterIds }
                    ?.subjectId
                selectedSubjectId = preferredSubId
                    ?.takeIf { id -> displayedSubjects.any { it.id == id } }
                    ?: displayedSubjects.first().id
                selectedChapterId = null
            }

            isBindingSpinners = true
            try {
                val subjectLabels = displayedSubjects.map { sub ->
                    val subChapters = ctx.chapters.filter { it.subjectId == sub.id }
                    val assignedInSub = subChapters.count { it.id in ctx.assignedChapterIds }
                    if (assignedInSub > 0) {
                        "🎯 ${sub.name} ($assignedInSub/${subChapters.size} নির্ধারিত)"
                    } else {
                        "${sub.name} (${subChapters.size} অধ্যায়)"
                    }
                }
                binding.spinnerStudySubject.adapter = makeSpinnerAdapter(subjectLabels)
                val subIdx = displayedSubjects.indexOfFirst { it.id == selectedSubjectId }.coerceAtLeast(0)
                binding.spinnerStudySubject.setSelection(subIdx, false)
            } finally {
                isBindingSpinners = false
            }

            bindChaptersForSelectedSubject()
        }
    }

    private fun bindChaptersForSelectedSubject() {
        val ctx = studyContext ?: return
        val subId = selectedSubjectId
        displayedChapters = if (subId != null) {
            ctx.chapters.filter { it.subjectId == subId }
        } else {
            emptyList()
        }

        if (displayedChapters.isEmpty()) {
            setLoading(false)
            loadedQuestions.clear()
            adapter.submit(emptyList(), currentSubjectName())
            showEmptyMessage("এই বিষয়ে এখনো কোনো অধ্যায় পাওয়া যায়নি।")
            return
        }

        if (displayedChapters.none { it.id == selectedChapterId }) {
            selectedChapterId = displayedChapters
                .firstOrNull { it.id in ctx.assignedChapterIds }
                ?.id ?: displayedChapters.first().id
        }

        isBindingSpinners = true
        try {
            val chapterLabels = displayedChapters.map { ch ->
                val prefix = if (ch.id in ctx.assignedChapterIds) "🎯 " else ""
                "${prefix}অধ্যায় ${ch.chapterNumber}: ${ch.title}"
            }
            binding.spinnerStudyChapter.adapter = makeSpinnerAdapter(chapterLabels)
            val chIdx = displayedChapters.indexOfFirst { it.id == selectedChapterId }.coerceAtLeast(0)
            binding.spinnerStudyChapter.setSelection(chIdx, false)
        } finally {
            isBindingSpinners = false
        }

        loadQuestionsForSelectedChapter(reset = true)
    }

    private fun loadQuestionsForSelectedChapter(reset: Boolean) {
        val chapterId = selectedChapterId ?: return
        if (reset) {
            loadedQuestions.clear()
            nextOffset = 0
            hasMorePages = false
            binding.btnStudyLoadMore.visibility = View.GONE
        }

        setLoading(true)
        lifecycleScope.launch {
            val res = SupabaseManager.fetchStudyQuestions(
                context = this@StudyActivity,
                chapterId = chapterId,
                limit = PAGE_SIZE,
                offset = nextOffset
            )
            setLoading(false)

            if (res.isFailure) {
                val err = res.exceptionOrNull()
                showEmptyMessage(
                    err?.let { SupabaseManager.friendlyErrorMessage(it) }
                        ?: "প্রশ্ন লোড করা যায়নি।"
                )
                return@launch
            }

            val page = res.getOrThrow()
            loadedQuestions.addAll(page)
            nextOffset += page.size
            hasMorePages = page.size >= PAGE_SIZE
            binding.btnStudyLoadMore.visibility = if (hasMorePages) View.VISIBLE else View.GONE
            renderFilteredQuestions()
        }
    }

    private fun renderFilteredQuestions() {
        val list = if (selectedTypeFilter == TYPE_ALL) {
            loadedQuestions.toList()
        } else {
            loadedQuestions.filter { it.questionType == selectedTypeFilter }
        }

        if (list.isEmpty()) {
            binding.rvStudyList.visibility = View.GONE
            binding.tvStudyEmpty.visibility = View.VISIBLE
            binding.tvStudyEmpty.text = if (loadedQuestions.isEmpty()) {
                "এই অধ্যায়ে এখনো কোনো প্রশ্ন পাওয়া যায়নি।"
            } else {
                "এই ধরনে কোনো প্রশ্ন নেই — 'সব ধরন' ট্যাপ করে দেখুন।"
            }
            binding.tvStudyCount.text = "মোট ০টি প্রশ্ন দেখাচ্ছে"
        } else {
            binding.tvStudyEmpty.visibility = View.GONE
            binding.rvStudyList.visibility = View.VISIBLE
            val suffix = if (hasMorePages) "+" else ""
            binding.tvStudyCount.text = "মোট ${list.size}${suffix}টি প্রশ্ন দেখাচ্ছে (${currentSubjectName()})"
            adapter.submit(list, currentSubjectName())
        }
    }

    private fun currentSubjectName(): String =
        displayedSubjects.firstOrNull { it.id == selectedSubjectId }?.name.orEmpty()

    private fun showEmptyMessage(msg: String) {
        binding.rvStudyList.visibility = View.GONE
        binding.btnStudyLoadMore.visibility = View.GONE
        binding.tvStudyEmpty.visibility = View.VISIBLE
        binding.tvStudyEmpty.text = msg
        binding.tvStudyCount.text = ""
    }

    private fun setLoading(loading: Boolean) {
        binding.progressStudy.visibility = if (loading) View.VISIBLE else View.GONE
        binding.btnStudyLoadMore.isEnabled = !loading
    }

    private fun makeSpinnerAdapter(labels: List<String>): ArrayAdapter<String> {
        return ArrayAdapter(
            this,
            android.R.layout.simple_spinner_item,
            labels
        ).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
    }

    private class StudyAdapter : RecyclerView.Adapter<StudyAdapter.VH>() {

        private val items = mutableListOf<RemoteStudyQuestion>()
        private var subjectTitle: String = ""

        fun submit(list: List<RemoteStudyQuestion>, subjectName: String) {
            items.clear()
            items.addAll(list)
            subjectTitle = subjectName
            notifyDataSetChanged()
        }

        class VH(val binding: ItemStudyCardBinding) : RecyclerView.ViewHolder(binding.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val b = ItemStudyCardBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return VH(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val q = items[position]
            val b = holder.binding
            val ctx = b.root.context

            b.tvStudySubject.text = subjectTitle.ifBlank { "পাঠ্যবিষয়" }
            val (typeLabel, badgeBg, badgeColor) = when (q.questionType) {
                QuestionTypes.TRUE_FALSE -> Triple("✅ সত্য / মিথ্যা", R.drawable.bg_badge_correct, R.color.success)
                QuestionTypes.FILL_BLANK -> Triple("✍️ শূন্যস্থান", R.drawable.bg_badge_mastered, R.color.warning)
                else -> Triple("📝 MCQ", R.drawable.bg_badge_retry, R.color.purple)
            }
            b.tvStudyMastery.text = typeLabel
            b.tvStudyMastery.setBackgroundResource(badgeBg)
            b.tvStudyMastery.setTextColor(ContextCompat.getColor(ctx, badgeColor))

            b.tvStudyQuestion.text = "${position + 1}. ${q.text}"

            if (q.questionType == QuestionTypes.MCQ && q.options.isNotEmpty()) {
                b.tvStudyOptions.visibility = View.VISIBLE
                b.tvStudyOptions.text = q.options.entries.joinToString("\n") { (k, v) ->
                    "${k.uppercase()}. $v"
                }
            } else if (q.questionType == QuestionTypes.FILL_BLANK && !q.hint.isNullOrBlank()) {
                b.tvStudyOptions.visibility = View.VISIBLE
                b.tvStudyOptions.text = "সংকেত: ${q.hint}"
            } else {
                b.tvStudyOptions.visibility = View.GONE
            }

            b.tvStudyAnswer.text = "✅ সঠিক উত্তর: ${q.answerDisplay}"

            if (q.explanation.isNotBlank()) {
                b.tvStudyExplanation.visibility = View.VISIBLE
                b.tvStudyExplanation.text = "💡 ${q.explanation}"
            } else {
                b.tvStudyExplanation.visibility = View.GONE
            }
        }
    }
}

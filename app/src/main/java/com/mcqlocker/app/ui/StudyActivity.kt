package com.mcqlocker.app.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.mcqlocker.app.data.LockerRepository
import com.mcqlocker.app.databinding.ActivityStudyBinding
import com.mcqlocker.app.databinding.ItemStudyCardBinding
import com.mcqlocker.app.engine.QuizEngine
import com.mcqlocker.app.model.Question
import com.mcqlocker.app.model.QuestionStat

class StudyActivity : AppCompatActivity() {

    private lateinit var binding: ActivityStudyBinding
    private lateinit var repository: LockerRepository

    private var allQuestions: List<Question> = emptyList()
    private var statsMap: Map<String, QuestionStat> = emptyMap()
    private var selectedSubject = "all"
    private var masteryTarget = 4

    private val adapter = StudyAdapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityStudyBinding.inflate(layoutInflater)
        setContentView(binding.root)
        title = "📖 পড়ার মোড"
        supportActionBar?.setDisplayHomeAsUpEnabled(true)

        repository = LockerRepository.getInstance(this)
        allQuestions = repository.getAllQuestions()
        statsMap = repository.getQuestionStats()
        masteryTarget = repository.getConfig().masteryStreakThreshold

        binding.rvStudyList.layoutManager = LinearLayoutManager(this)
        binding.rvStudyList.adapter = adapter

        buildTabs()
        renderFiltered()
    }

    override fun onSupportNavigateUp(): Boolean {
        finish()
        return true
    }

    private fun buildTabs() {
        binding.studyTabsContainer.removeAllViews()
        val tabs = listOf(
            "all" to "সবগুলো",
            "math" to "গণিত",
            "en" to "English",
            "bn" to "বাংলা",
            "sci" to "বিজ্ঞান"
        )
        for ((key, titleText) in tabs) {
            val btn = MaterialButton(this, null, com.google.android.material.R.attr.materialButtonOutlinedStyle).apply {
                text = titleText
                isAllCaps = false
                setOnClickListener {
                    selectedSubject = key
                    renderFiltered()
                }
            }
            val lp = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = 16
            }
            binding.studyTabsContainer.addView(btn, lp)
        }
    }

    private fun renderFiltered() {
        val list = if (selectedSubject == "all") {
            allQuestions
        } else {
            allQuestions.filter { it.subject == selectedSubject }
        }
        binding.tvStudyCount.text = "মোট ${list.size}টি প্রশ্ন দেখাচ্ছে"
        adapter.submit(list, statsMap, masteryTarget)
    }

    private class StudyAdapter : RecyclerView.Adapter<StudyAdapter.VH>() {

        private val items = mutableListOf<Question>()
        private var stats: Map<String, QuestionStat> = emptyMap()
        private var masteryTarget = 4

        fun submit(list: List<Question>, statsMap: Map<String, QuestionStat>, target: Int) {
            items.clear()
            items.addAll(list)
            stats = statsMap
            masteryTarget = target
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
            val st = stats[q.id]
            val now = System.currentTimeMillis()

            b.tvStudySubject.text = QuizEngine.subjectDisplayName(q.subject)
            b.tvStudyMastery.text = when {
                st != null && st.isMuted(now) -> "🏆 মাস্টার্ড (১ মাস বিরতি)"
                st != null && st.consecutiveCorrect > 0 -> "🔥 পরপর ${st.consecutiveCorrect}/$masteryTarget"
                st != null && st.lastWrong -> "🔁 আগের ভুল"
                else -> "✨ নতুন"
            }

            b.tvStudyQuestion.text = "${position + 1}. ${q.q}"
            val correctAns = q.options.getOrNull(q.answer) ?: ""
            b.tvStudyAnswer.text = "✅ সঠিক উত্তর: $correctAns"

            if (q.explanation.isNotBlank()) {
                b.tvStudyExplanation.visibility = View.VISIBLE
                b.tvStudyExplanation.text = "💡 ${q.explanation}"
            } else {
                b.tvStudyExplanation.visibility = View.GONE
            }
        }
    }
}

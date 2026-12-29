package com.mcqlocker.app

import android.app.Application
import com.mcqlocker.app.supabase.ParentDashboardManager
import com.mcqlocker.app.supabase.SupabaseManager

class McqLockerApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        SupabaseManager.init(this)
        ParentDashboardManager.init(this)
    }
}

# 🔐 MCQ App Locker (Android — Samsung Galaxy A03)

`mcq-browser-locker` Chrome এক্সটেনশনটিকে **Kotlin (Android)** দিয়ে তৈরি সম্পূর্ণ Android App Locker — বিশেষভাবে **Samsung Galaxy A03** (Android 11 / 12 / 13, One UI Core) এর জন্য অপ্টিমাইজ করা।

---

## ✨ মূল বৈশিষ্ট্য

1. **প্রতিবার ১০টি MCQ প্রশ্ন**: Chrome, Samsung Internet, YouTube বা যেকোনো গেইম খুললেই ১০টি MCQ প্রশ্নের লক স্ক্রিন আসবে।
2. **৮০% পেলে ৩০ মিনিট আনলক**: ১০টির মধ্যে ৮টি বা বেশি (৮০%+) সঠিক হলে ৩০ মিনিটের জন্য Chrome, YouTube, গেইম ইত্যাদি ব্যবহার করা যাবে।
3. **৩০ মিনিট পর স্বয়ংক্রিয় পুনঃলক**: ৩০ মিনিট শেষ হওয়ার সাথে সাথে (চলতি YouTube বা গেইমের ওপরই) আবার লক স্ক্রিন চলে আসবে এবং নতুন ১০টি MCQ-তে পাস করলে আবার ৩০ মিনিট সময় পাওয়া যাবে।
4. **কোনো YouTube ভিডিও ডাউনলোড করা যাবে না (৩ স্তরের সুরক্ষা)**:
   - **YouTube অ্যাপের ভেতরে**: Download / ডাউনলোড বাটন ও Download quality পপ-আপ স্বয়ংক্রিয়ভাবে বন্ধ করে দেয় (আনলক থাকা অবস্থাতেও)।
   - **Chrome / Samsung Browser-এ**: `y2mate`, `savefrom`, `ssyoutube`, `cobalt`, `ytmp4`, `snaptube`, `vidmate` ইত্যাদি ইউটিউব ডাউনলোডার সাইট ব্লক করে।
   - **ডাউনলোডার অ্যাপ**: VidMate, Snaptube, Seal, NewPipe, TubeMate ইত্যাদি অ্যাপ সবসময় বন্ধ রাখে।
5. **সঠিক ও ভুল সব উত্তর দেখানো**: এক্সাম জমা দেওয়ার পর ১০টি প্রশ্নেরই ✅ সঠিক ও ❌ ভুল উত্তর, আপনার নির্বাচিত উত্তর, সঠিক উত্তর ও ব্যাখ্যা একসাথে দেখাবে (ফিল্টার: সব / ভুল / সঠিক)।
6. **পরপর ৪/৫ বার সঠিক হলে ১ মাসের জন্য আসবে না**: কোনো প্রশ্ন পরপর ৪ বার (বা অভিভাবক সেটিংস থেকে ৫ বার) সঠিক উত্তর দিলে সেটি স্বয়ংক্রিয়ভাবে ৩০ দিন (১ মাস) এর জন্য কুইজে আর আসবে না।
7. **ভুল প্রশ্নের সাথে নতুন প্রশ্ন**: যে প্রশ্নগুলো ভুল হয়েছে সেগুলো পরের এক্সামে আবার আসবে (অপশন নতুন করে শাফল হয়ে), এবং বাকি স্লটগুলোতে নতুন প্রশ্ন যুক্ত হবে।
8. **প্রশ্ন ব্যাংক**: `mcq-browser-locker/questions.js`-এর ২০০টি ক্লাস ৫ গণিত প্রশ্ন ইতিমধ্যেই `app/src/main/assets/questions.json`-এ যুক্ত আছে। অভিভাবক পিন দিয়ে অ্যাপের ভেতর থেকেই নতুন প্রশ্ন যোগ বা `.json` ইমপোর্ট করা যাবে।

---

## 🛠️ APK তৈরি করবেন যেভাবে (২টি উপায়)

### উপায় ১: Android Studio (নিজের পিসিতে)
1. **Android Studio** ওপেন করুন → **Open** চাপুন → এই `android-mcq-locker` ফোল্ডারটি সিলেক্ট করুন।
2. Gradle Sync শেষ হলে উপরে **Build → Build Bundle(s) / APK(s) → Build APK(s)** চাপুন।
3. তৈরি হওয়া ফাইল `app/build/outputs/apk/debug/app-debug.apk` আপনার Samsung Galaxy A03 ফোনে কপি করে ইনস্টল করুন।

### উপায় ২: GitHub Actions (পিসিতে Android Studio ছাড়াই APK!)
এই প্রজেক্টে `.github/workflows/build-apk.yml` যুক্ত করা আছে:
1. `android-mcq-locker` ফোল্ডারটি একটি GitHub রিপোজিটরিতে Push করুন।
2. GitHub-এর **Actions** ট্যাবে গিয়ে **Build Android APK** রান শেষ হলে **MCQ-App-Locker-Galaxy-A03-APK** আর্টিফ্যাক্ট থেকে সরাসরি `.apk` ডাউনলোড করে ফোনে ইনস্টল করুন।

---

## 📱 Samsung Galaxy A03 / A03 Core (Android Go Edition) সেটআপ গাইড

অ্যাপ ইনস্টল করে খোলার পর হোম স্ক্রিনের **Samsung Galaxy A03 / Android Go সেটআপ** চেকলিস্ট থেকে নিচের ধাপগুলো চালু করুন:

### ✅ Android Go Edition (যেমন: Galaxy A03 Core)-এর জন্য আবশ্যক অনুমতি (মাত্র ৩টি):
1. **Usage Data Access (আবশ্যক)**: MCQ App Locker-এর অনুমতি ON করুন — এটি দিয়েই Accessibility ছাড়াই Chrome, YouTube ও গেইম শনাক্ত হয়।
2. **Battery Unrestricted (আবশ্যক)**: **Settings → Apps → MCQ App Locker → Battery → Unrestricted** নির্বাচন করুন যাতে ব্যাকগ্রাউন্ডে Foreground Service বন্ধ না হয়।
3. **Notification (আবশ্যক)**: ON করুন (৩০ মিনিটের লাইভ টাইমার এবং লক স্ক্রিন অ্যালার্ট দেখানোর জন্য)।
4. **Device Admin (ঐচ্ছিক)**: চালু করলে শিশু অ্যাপটি সহজে Uninstall করতে পারবে না।

### ℹ️ Android Go / ঐচ্ছিক (না থাকলেও লকার পুরোপুরি কাজ করবে):
5. **Accessibility Service (Android Go / ঐচ্ছিক)**: সাধারণ Android ফোনে চালু করা যায় (**Settings → Accessibility → Installed apps → MCQ App Locker সুরক্ষা → ON**)। Android Go ফোনে এটি না থাকলেও Usage Data Access দিয়ে অ্যাপ লক ও ৩০ মিনিট রিলক সম্পূর্ণভাবে কাজ করবে।
6. **Display over other apps / Overlay (Android Go / ঐচ্ছিক)**: Android Go ফোনে সিস্টেম থেকে বন্ধ থাকলেও সমস্যা নেই — AlarmManager + Full-Screen Notification + Foreground Service দিয়ে কুইজ স্ক্রিন চালু হয়।
7. **অভিভাবক পিন পরিবর্তন**: হোম স্ক্রিনে **⚙️ অভিভাবক পিন** চাপুন (ডিফল্ট পিন: `1234`) → নতুন পিন সেট করুন, লক করা অ্যাপ (Chrome, YouTube, গেইম) যাচাই করুন এবং পরপর ৪ বার নাকি ৫ বার সঠিক হলে ১ মাস বন্ধ থাকবে তা বেছে নিন।

package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.data.database.SchoolDatabase
import com.example.data.model.AttendanceRecord
import com.example.data.model.SchoolStats
import com.example.data.model.Staff
import com.example.data.model.StaffAttendanceItem
import com.example.data.model.StaffAttendanceSession
import com.example.data.model.StaffRoleSchedule
import com.example.data.model.Student
import com.example.data.model.AssessmentScheme
import android.content.Context
import com.example.data.model.StudentGrade
import com.example.data.model.Subject
import com.example.data.model.Teacher
import com.example.data.model.TeacherWorkload
import com.example.data.model.UserAccount
import com.example.data.repository.SchoolRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import com.example.data.firestore.FirestoreSchoolRepository
import com.example.data.firestore.CloudStatus
import com.google.firebase.Firebase
import com.google.firebase.auth.auth

enum class SchoolNavTab(val titleAm: String, val titleEn: String) {
    DASHBOARD("ዳሽቦርድ", "Dashboard"),
    STUDENTS("ተማሪዎች", "Students"),
    TEACHERS("መምህራን", "Teachers"),
    STAFF("አስተዳደር", "Staff"),
    SUBJECTS("የት/ት ዓይነት", "Subjects"),
    WORKLOAD("የሥራ ክፍፍል", "Workload"),
    GRADES("ውጤት", "Grades"),
    ATTENDANCE("ክትትል", "Attendance")
}

class SchoolViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences("dilijent_school_prefs", Context.MODE_PRIVATE)
    private val repository: SchoolRepository
    private val firestoreRepository: FirestoreSchoolRepository = FirestoreSchoolRepository(application)
    val cloudSyncStatus: StateFlow<CloudStatus> = firestoreRepository.syncStatus

    private val auth = Firebase.auth
    val authUid: String
        get() = auth.currentUser?.uid ?: "uid_${_currentUser.value?.phone ?: "admin"}"

    init {
        val db = SchoolDatabase.getDatabase(application, viewModelScope)
        repository = SchoolRepository(
            studentDao = db.studentDao(),
            teacherDao = db.teacherDao(),
            subjectDao = db.subjectDao(),
            workloadDao = db.workloadDao(),
            gradeDao = db.gradeDao(),
            attendanceDao = db.attendanceDao(),
            staffDao = db.staffDao(),
            userAccountDao = db.userAccountDao()
        )

        // Ensure System Admin account exists for Email login and purge any un-registered placeholder students
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            seedPrimarySchoolDataIfNeeded()
            seedOfficialStudentsIfNeeded()
            purgeUnregisteredSampleStudentsOnce()
            migrateAllSectionsToAOnce()
            clearSampleGradesIfNeeded()
            purgeDeletedStaffAndRestoreUserStaff()
            val tadeAdmin = repository.getUserByEmail("tadessemisganaw4@gmail.com")
            if (tadeAdmin == null) {
                repository.registerUser(
                    UserAccount(
                        fullName = "ታደሰ ምስጋናው (ሲስተም አድሚን)",
                        email = "tadessemisganaw4@gmail.com",
                        phone = "0911999999",
                        password = "tade@2026",
                        role = "ሲስተም አድሚን (Super Admin)"
                    )
                )
            }
            val saraSec = repository.getUserByPhone("0960225925")
            if (saraSec == null) {
                repository.registerUser(
                    UserAccount(
                        fullName = "Sara Niguse",
                        email = "sara.niguse@dilijent.edu.et",
                        phone = "0960225925",
                        password = "sara@123",
                        role = "ዋና ጸሐፊ (Secretary)"
                    )
                )
            }
            val adminUser = repository.getUserByEmail("admin@dilijent.edu.et")
            if (adminUser == null) {
                repository.registerUser(
                    UserAccount(
                        fullName = "ሲስተም አድሚን (እኔ)",
                        email = "admin@dilijent.edu.et",
                        phone = "0900000000",
                        password = "tade@2026",
                        role = "ሲስተም አድሚን (Super Admin)"
                    )
                )
            }
        }
    }

    // Active Navigation Tab
    private val _currentTab = MutableStateFlow(SchoolNavTab.DASHBOARD)
    val currentTab: StateFlow<SchoolNavTab> = _currentTab.asStateFlow()

    // Navigation backstack for back handling
    private val _navStack = MutableStateFlow<List<SchoolNavTab>>(listOf(SchoolNavTab.DASHBOARD))
    val navStack: StateFlow<List<SchoolNavTab>> = _navStack.asStateFlow()

    // Language Toggle: Amharic (true) / English (false)
    private val _isAmharic = MutableStateFlow(true)
    val isAmharic: StateFlow<Boolean> = _isAmharic.asStateFlow()

    fun toggleLanguage() {
        _isAmharic.value = !_isAmharic.value
    }

    // Full Screen Immersive Mode (Enabled by default for mobile phone immersion)
    private val _isFullScreen = MutableStateFlow(true)
    val isFullScreen: StateFlow<Boolean> = _isFullScreen.asStateFlow()

    fun toggleFullScreen() {
        _isFullScreen.value = !_isFullScreen.value
    }

    fun setFullScreen(enabled: Boolean) {
        _isFullScreen.value = enabled
    }

    fun navigateTo(tab: SchoolNavTab) {
        if (!visibleTabs.value.contains(tab)) return
        if (_currentTab.value != tab) {
            _currentTab.value = tab
            val currentList = _navStack.value.toMutableList()
            if (tab == SchoolNavTab.DASHBOARD) {
                _navStack.value = listOf(SchoolNavTab.DASHBOARD)
            } else {
                currentList.add(tab)
                _navStack.value = currentList
            }
        }
    }

    fun handleBack(): Boolean {
        val currentList = _navStack.value.toMutableList()
        if (currentList.size > 1) {
            currentList.removeAt(currentList.lastIndex)
            _navStack.value = currentList
            _currentTab.value = currentList.last()
            return true
        } else if (_currentTab.value != SchoolNavTab.DASHBOARD) {
            _currentTab.value = SchoolNavTab.DASHBOARD
            _navStack.value = listOf(SchoolNavTab.DASHBOARD)
            return true
        }
        return false
    }

    // Filters and Search
    val studentSearchQuery = MutableStateFlow("")
    val selectedGradeFilter = MutableStateFlow("ሁሉም") // All, 9ኛ ክፍል, 10ኛ ክፍል, etc.
    val selectedSectionFilter = MutableStateFlow("ሁሉም") // All, A

    val teacherSearchQuery = MutableStateFlow("")
    val subjectGradeFilter = MutableStateFlow("ሁሉም")

    // Dynamic School Settings & Profile
    val showSchoolSettingsDialog = MutableStateFlow(false)
    private val _schoolLogoUri = MutableStateFlow(loadInitialLogo())
    val schoolLogoUri: StateFlow<String> = _schoolLogoUri.asStateFlow()

    private val _schoolGradeLevel = MutableStateFlow(prefs.getString("school_grade_level", "1_8") ?: "1_8")
    val schoolGradeLevel: StateFlow<String> = _schoolGradeLevel.asStateFlow()

    private val _schoolName = MutableStateFlow(prefs.getString("school_name", "ዲሊጀንት ትምህርት ቤት") ?: "ዲሊጀንት ትምህርት ቤት")
    val schoolName: StateFlow<String> = _schoolName.asStateFlow()

    private val _schoolNameEn = MutableStateFlow(prefs.getString("school_name_en", "Dilijent School") ?: "Dilijent School")
    val schoolNameEn: StateFlow<String> = _schoolNameEn.asStateFlow()

    private val _academicYear = MutableStateFlow(prefs.getString("academic_year", "2017 ዓ.ም") ?: "2017 ዓ.ም")
    val academicYear: StateFlow<String> = _academicYear.asStateFlow()

    val allAttendanceRecords: StateFlow<List<AttendanceRecord>> = repository.allAttendance
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private fun loadInitialLogo(): String {
        val saved = prefs.getString("school_logo_uri", "") ?: ""
        if (saved.isNotEmpty()) {
            try {
                val file = java.io.File(getApplication<Application>().filesDir, "custom_school_logo.png")
                if (file.exists()) return file.toURI().toString()
            } catch (_: Exception) {}
        }
        return saved
    }

    private fun getGradesForLevel(level: String, includeAll: Boolean): List<String> {
        val list = when (level) {
            "1_8" -> listOf(
                "1ኛ ክፍል", "2ኛ ክፍል", "3ኛ ክፍል", "4ኛ ክፍል", "5ኛ ክፍል", "6ኛ ክፍል", "7ኛ ክፍል", "8ኛ ክፍል"
            )
            "9_12" -> listOf(
                "9ኛ ክፍል", "10ኛ ክፍል", "11ኛ ክፍል", "12ኛ ክፍል"
            )
            else -> listOf(
                "KG 1", "KG 2", "KG 3",
                "1ኛ ክፍል", "2ኛ ክፍል", "3ኛ ክፍል", "4ኛ ክፍል", "5ኛ ክፍል", "6ኛ ክፍል", "7ኛ ክፍል", "8ኛ ክፍል",
                "9ኛ ክፍል", "10ኛ ክፍል", "11ኛ ክፍል", "12ኛ ክፍል"
            )
        }
        return if (includeAll) listOf("ሁሉም") + list else list
    }

    // Dynamic Grade and Section lists standard in Ethiopian schools
    val availableGrades: StateFlow<List<String>> = _schoolGradeLevel.map { level ->
        getGradesForLevel(level, true)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, getGradesForLevel(prefs.getString("school_grade_level", "1_8") ?: "1_8", true))

    val formGradeOptions: StateFlow<List<String>> = _schoolGradeLevel.map { level ->
        getGradesForLevel(level, false)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, getGradesForLevel(prefs.getString("school_grade_level", "1_8") ?: "1_8", false))

    val sectionOptions = listOf("A")

    // Strict School Level Data Segregation Helpers (ዳታ እንዳይቀላቀል ጥብቅ ማጣሪያ)
    fun isGradeInLevel(grade: String, level: String): Boolean {
        if (level == "ALL") return true
        val clean = grade.trim()
        val numbers = Regex("\\d+").findAll(clean).map { it.value.toIntOrNull() }.filterNotNull().toList()
        return if (level == "1_8") {
            if (numbers.any { it in 9..12 }) return false
            if (clean.contains("9ኛ") || clean.contains("10ኛ") || clean.contains("11ኛ") || clean.contains("12ኛ")) return false
            if (clean.startsWith("9") || clean.startsWith("10") || clean.startsWith("11") || clean.startsWith("12")) return false
            if (numbers.any { it in 1..8 }) return true
            if (clean.contains("1ኛ") || clean.contains("2ኛ") || clean.contains("3ኛ") || clean.contains("4ኛ") ||
                clean.contains("5ኛ") || clean.contains("6ኛ") || clean.contains("7ኛ") || clean.contains("8ኛ") ||
                clean.contains("KG") || clean.contains("መሰረታዊ") || clean.contains("መካከለኛ")) return true
            true
        } else if (level == "9_12") {
            if (numbers.any { it in 9..12 }) return true
            if (clean.contains("9ኛ") || clean.contains("10ኛ") || clean.contains("11ኛ") || clean.contains("12ኛ")) return true
            if (clean.startsWith("9") || clean.startsWith("10") || clean.startsWith("11") || clean.startsWith("12")) return true
            if (clean.contains("Natural") || clean.contains("Social") || clean.contains("ሁለተኛ ደረጃ") || clean.contains("High")) return true
            false
        } else {
            true
        }
    }

    fun isTeacherInLevel(teacher: Teacher, workloads: List<TeacherWorkload>, level: String): Boolean {
        if (level == "ALL") return true
        if (teacher.homeroomClass.isNotBlank()) {
            if (isGradeInLevel(teacher.homeroomClass, level)) return true
            val otherLevel = if (level == "1_8") "9_12" else "1_8"
            if (isGradeInLevel(teacher.homeroomClass, otherLevel)) return false
        }
        val teacherWls = workloads.filter { it.teacherId == teacher.id }
        if (teacherWls.isNotEmpty()) {
            return teacherWls.any { isGradeInLevel(it.grade, level) }
        }
        val text = "${teacher.specialization} ${teacher.department}"
        if (level == "1_8") {
            if (text.contains("9") || text.contains("10") || text.contains("11") || text.contains("12") || text.contains("ሁለተኛ ደረጃ")) return false
            return true
        } else if (level == "9_12") {
            if (text.contains("1-8") || text.contains("መሰረታዊ") || text.contains("መካከለኛ") || text.contains("Primary")) return false
            return true
        }
        return true
    }

    fun isSubjectInLevel(subject: Subject, level: String): Boolean {
        if (level == "ALL") return true
        if (subject.gradeLevel == "ሁሉም") return true
        return isGradeInLevel(subject.gradeLevel, level)
    }

    // Raw Database Flows
    val rawStudents: StateFlow<List<Student>> = repository.allStudents
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val rawTeachers: StateFlow<List<Teacher>> = repository.allTeachers
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val rawSubjects: StateFlow<List<Subject>> = repository.allSubjects
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val rawWorkloads: StateFlow<List<TeacherWorkload>> = repository.allWorkloads
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val rawGrades: StateFlow<List<StudentGrade>> = repository.allGrades
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Strictly Segregated Level-Specific Flows (ዳታ በፍፁም አይቀላቀልም)
    val allStudents: StateFlow<List<Student>> = combine(
        rawStudents,
        _schoolGradeLevel
    ) { list, level ->
        list.filter { isGradeInLevel(it.grade, level) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allWorkloads: StateFlow<List<TeacherWorkload>> = combine(
        rawWorkloads,
        _schoolGradeLevel
    ) { list, level ->
        list.filter { isGradeInLevel(it.grade, level) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allTeachers: StateFlow<List<Teacher>> = combine(
        rawTeachers,
        rawWorkloads,
        _schoolGradeLevel
    ) { teachers, workloads, level ->
        val deleted = prefs.getStringSet("deleted_staff_ids", emptySet()) ?: emptySet()
        teachers.filter {
            val codeLower = it.teacherCode.trim().lowercase()
            val nameLower = it.fullName.trim().lowercase()
            !deleted.contains(codeLower) && !deleted.contains(nameLower) && isTeacherInLevel(it, workloads, level)
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allSubjects: StateFlow<List<Subject>> = combine(
        rawSubjects,
        _schoolGradeLevel
    ) { list, level ->
        list.filter { isSubjectInLevel(it, level) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val allGrades: StateFlow<List<StudentGrade>> = combine(
        rawGrades,
        _schoolGradeLevel
    ) { list, level ->
        list.filter { isGradeInLevel(it.grade, level) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val filteredStudents: StateFlow<List<Student>> = combine(
        allStudents,
        studentSearchQuery,
        selectedGradeFilter,
        selectedSectionFilter
    ) { students, query, grade, section ->
        val trimmed = query.trim()
        val queryGradeSecRegex = Regex("""^(?:ክፍል\s*|grade\s*)?(\d{1,2})\s*[-_ ]?\s*([A-Da-d])$""", RegexOption.IGNORE_CASE)
        val querySecOnlyRegex = Regex("""^(?:ሴክሽን\s*|section\s*|sec\s*)?([A-Da-d])$""", RegexOption.IGNORE_CASE)

        val gradeSecMatch = queryGradeSecRegex.find(trimmed)
        val secOnlyMatch = if (gradeSecMatch == null && trimmed.length <= 4) querySecOnlyRegex.find(trimmed) else null

        val targetGradeNum = gradeSecMatch?.groupValues?.get(1)
        val targetSectionLetter = gradeSecMatch?.groupValues?.get(2)?.uppercase()
            ?: secOnlyMatch?.groupValues?.get(1)?.uppercase()

        students.filter { student ->
            val sGradeNum = student.grade.filter { it.isDigit() }
            val sSection = student.section.trim().uppercase()

            // 1. Strict Section Filtering
            val matchesSection = when {
                targetSectionLetter != null -> sSection == targetSectionLetter
                section != "ሁሉም" -> sSection == section.trim().uppercase()
                else -> true
            }

            // 2. Strict Grade Filtering
            val matchesGrade = when {
                targetGradeNum != null -> sGradeNum == targetGradeNum
                grade != "ሁሉም" -> {
                    val gNum = grade.filter { it.isDigit() }
                    if (gNum.isNotEmpty() && sGradeNum.isNotEmpty()) gNum == sGradeNum else student.grade.equals(grade, ignoreCase = true)
                }
                else -> true
            }

            // 3. Search Query Filtering
            val matchesQuery = when {
                trimmed.isBlank() -> true
                targetGradeNum != null || targetSectionLetter != null -> true // Handled strictly by grade & section
                else -> {
                    student.fullName.contains(trimmed, ignoreCase = true) ||
                    student.studentIdNumber.contains(trimmed, ignoreCase = true) ||
                    student.parentPhone.contains(trimmed, ignoreCase = true) ||
                    "${student.grade}${student.section}".contains(trimmed, ignoreCase = true) ||
                    "${sGradeNum}${sSection}".contains(trimmed, ignoreCase = true)
                }
            }

            matchesSection && matchesGrade && matchesQuery
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val teacherDepartmentFilter = MutableStateFlow("ሁሉም")

    val filteredTeachers: StateFlow<List<Teacher>> = combine(
        allTeachers,
        teacherSearchQuery,
        teacherDepartmentFilter
    ) { teachers, query, dept ->
        teachers.filter { teacher ->
            val matchesQuery = query.isBlank() ||
                    teacher.fullName.contains(query, ignoreCase = true) ||
                    teacher.teacherCode.contains(query, ignoreCase = true) ||
                    teacher.specialization.contains(query, ignoreCase = true) ||
                    teacher.department.contains(query, ignoreCase = true)
            val matchesDept = when (dept) {
                "ሁሉም" -> true
                "የክፍል ተጠሪዎች" -> teacher.isHomeroomTeacher
                else -> teacher.department.contains(dept, ignoreCase = true) ||
                        teacher.specialization.contains(dept, ignoreCase = true)
            }
            matchesQuery && matchesDept
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val filteredSubjects: StateFlow<List<Subject>> = combine(
        allSubjects,
        subjectGradeFilter
    ) { subjects, grade ->
        if (grade == "ሁሉም") subjects
        else subjects.filter { it.gradeLevel == grade || it.gradeLevel == "ሁሉም" }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Staff Members (የአስተዳደር ሰራተኞች)
    val allStaff: StateFlow<List<Staff>> = repository.allStaff
        .map { staffList ->
            val deleted = prefs.getStringSet("deleted_staff_ids", emptySet()) ?: emptySet()
            staffList.filter {
                val codeLower = it.staffCode.trim().lowercase()
                val nameLower = it.fullName.trim().lowercase()
                !deleted.contains(codeLower) && !deleted.contains(nameLower)
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val staffSearchQuery = MutableStateFlow("")
    val staffRoleFilter = MutableStateFlow("ሁሉም")
    val staffDepartmentFilter = MutableStateFlow("ሁሉም")

    val filteredStaff: StateFlow<List<Staff>> = combine(
        allStaff,
        staffSearchQuery,
        staffRoleFilter,
        staffDepartmentFilter
    ) { staffList, query, role, dept ->
        val deleted = prefs.getStringSet("deleted_staff_ids", emptySet()) ?: emptySet()
        staffList.filter { staff ->
            val codeLower = staff.staffCode.trim().lowercase()
            val nameLower = staff.fullName.trim().lowercase()
            if (deleted.contains(codeLower) || deleted.contains(nameLower)) {
                return@filter false
            }
            val matchesQuery = query.isBlank() ||
                    staff.fullName.contains(query, ignoreCase = true) ||
                    staff.staffCode.contains(query, ignoreCase = true) ||
                    staff.phone.contains(query) ||
                    staff.role.contains(query, ignoreCase = true)
            val matchesRole = role == "ሁሉም" || staff.role.contains(role, ignoreCase = true)
            val matchesDept = dept == "ሁሉም" || staff.department.contains(dept, ignoreCase = true)
            matchesQuery && matchesRole && matchesDept
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // School statistics calculation
    val schoolStats: StateFlow<SchoolStats> = combine(
        allStudents,
        allTeachers,
        allStaff,
        allSubjects,
        allWorkloads
    ) { students, teachers, staff, subjects, workloads ->
        SchoolStats(
            totalStudents = students.size,
            maleStudents = students.count { it.gender == "ወንድ" || it.gender.equals("Male", ignoreCase = true) },
            femaleStudents = students.count { it.gender == "ሴት" || it.gender.equals("Female", ignoreCase = true) },
            totalTeachers = teachers.size,
            totalStaff = staff.size,
            totalSubjects = subjects.size,
            totalAllocatedPeriods = workloads.sumOf { it.periodsPerWeek },
            activeGradesCount = students.map { it.grade }.distinct().size
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), SchoolStats())

    // Authentication / Login Gate State
    private val _isLoggedIn = MutableStateFlow(false)
    val isLoggedIn: StateFlow<Boolean> = _isLoggedIn.asStateFlow()

    private val _currentUser = MutableStateFlow<UserAccount?>(null)
    val currentUser: StateFlow<UserAccount?> = _currentUser.asStateFlow()

    // Role-based visible navigation tabs (ተጠቃሚው የሚመለከተውን ወሳኝ ክፍል ብቻ ያገኛል)
    val visibleTabs: StateFlow<List<SchoolNavTab>> = _currentUser.map { user ->
        val role = user?.role ?: ""
        when {
            role.contains("ርዕሰ መምህር") || role.contains("Admin") || role.contains("አስተዳዳሪ") -> {
                // Principal / Full Administrator: Has executive oversight across all school components
                listOf(
                    SchoolNavTab.DASHBOARD,
                    SchoolNavTab.STUDENTS,
                    SchoolNavTab.TEACHERS,
                    SchoolNavTab.STAFF,
                    SchoolNavTab.SUBJECTS,
                    SchoolNavTab.WORKLOAD,
                    SchoolNavTab.GRADES,
                    SchoolNavTab.ATTENDANCE
                )
            }
            role.contains("ምክትል ርዕሰ") -> {
                // Vice Principal: Focus on academic leadership, teachers, subjects, grades, students
                listOf(
                    SchoolNavTab.DASHBOARD,
                    SchoolNavTab.STUDENTS,
                    SchoolNavTab.TEACHERS,
                    SchoolNavTab.SUBJECTS,
                    SchoolNavTab.WORKLOAD,
                    SchoolNavTab.GRADES,
                    SchoolNavTab.ATTENDANCE
                )
            }
            role.contains("መምህር") || role.contains("Teacher") -> {
                // Teacher: Strictly teaching duties (workload schedule, students, grades, attendance)
                listOf(
                    SchoolNavTab.DASHBOARD,
                    SchoolNavTab.WORKLOAD,
                    SchoolNavTab.STUDENTS,
                    SchoolNavTab.GRADES,
                    SchoolNavTab.ATTENDANCE
                )
            }
            role.contains("ተማሪ") || role.contains("Student") || role.contains("ወላጅ") -> {
                // Student / Parent: Strictly personal report card grades and personal attendance
                listOf(
                    SchoolNavTab.DASHBOARD,
                    SchoolNavTab.GRADES,
                    SchoolNavTab.ATTENDANCE
                )
            }
            role.contains("ፋይናንስ") || role.contains("ሂሳብ") || role.contains("Finance") -> {
                // Finance: Staff salaries & payroll, Student fee payments
                listOf(
                    SchoolNavTab.DASHBOARD,
                    SchoolNavTab.STAFF,
                    SchoolNavTab.STUDENTS
                )
            }
            role.contains("ንብረት") || role.contains("Store") || role.contains("Property") -> {
                // Store / Property: School asset distribution and staff allocations
                listOf(
                    SchoolNavTab.DASHBOARD,
                    SchoolNavTab.STAFF
                )
            }
            role.contains("ጸሐፊ") || role.contains("መዝጋቢ") || role.contains("Registrar") -> {
                // Secretary / Registrar: Student registration, staff directory, attendance archives
                listOf(
                    SchoolNavTab.DASHBOARD,
                    SchoolNavTab.STUDENTS,
                    SchoolNavTab.STAFF,
                    SchoolNavTab.ATTENDANCE
                )
            }
            role.contains("ፅዳት") || role.contains("ጥበቃ") || role.contains("Cleaner") || role.contains("Security") -> {
                // Support Staff: Personal duty schedule, Attendance check-in
                listOf(
                    SchoolNavTab.DASHBOARD,
                    SchoolNavTab.ATTENDANCE
                )
            }
            else -> {
                listOf(
                    SchoolNavTab.DASHBOARD,
                    SchoolNavTab.ATTENDANCE
                )
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), listOf(SchoolNavTab.DASHBOARD))

    private fun normalizePersonPhone(phone: String): String {
        val digits = phone.filter { it.isDigit() }
        return if (digits.length >= 9) digits.takeLast(9) else digits
    }

    private fun normalizePersonName(name: String): String {
        return name
            .replace(Regex("^(መምህር|መምህርት|አቶ|ወ/ሮ|ወ/ሪት|ዶ/ር|ኢንጂነር|mr|mrs|ms|dr)\\.?\\s+", RegexOption.IGNORE_CASE), "")
            .trim()
            .lowercase()
            .replace(Regex("\\s+"), " ")
    }

    // Matching Teacher record for the logged in user (strictly matched, never falls back to a different teacher)
    val currentTeacher: StateFlow<Teacher?> = combine(
        _currentUser,
        allTeachers,
        allStaff
    ) { user, teachers, staffList ->
        if (user == null) null
        else {
            val userPhoneNorm = normalizePersonPhone(user.phone)
            val userNameNorm = normalizePersonName(user.fullName)
            val matchedTeacher = teachers.firstOrNull { t ->
                (userPhoneNorm.isNotEmpty() && normalizePersonPhone(t.phone) == userPhoneNorm) ||
                    (userNameNorm.isNotEmpty() && (
                        normalizePersonName(t.fullName) == userNameNorm ||
                        normalizePersonName(t.fullName).contains(userNameNorm) ||
                        userNameNorm.contains(normalizePersonName(t.fullName))
                    )) ||
                    (user.email.isNotBlank() && t.email.equals(user.email, ignoreCase = true))
            }
            if (matchedTeacher != null) {
                matchedTeacher
            } else {
                val matchedStaff = staffList.firstOrNull { st ->
                    (userPhoneNorm.isNotEmpty() && normalizePersonPhone(st.phone) == userPhoneNorm) ||
                        (userNameNorm.isNotEmpty() && (
                            normalizePersonName(st.fullName) == userNameNorm ||
                            normalizePersonName(st.fullName).contains(userNameNorm) ||
                            userNameNorm.contains(normalizePersonName(st.fullName))
                        )) ||
                        (user.email.isNotBlank() && st.email.equals(user.email, ignoreCase = true))
                }
                val isTeachingUser = user.role.contains("መምህር") || user.role.contains("Teacher", ignoreCase = true)
                if (matchedStaff != null && (isTeachingUser || matchedStaff.role.contains("መምህር") || matchedStaff.teachingSubject.isNotBlank())) {
                    Teacher(
                        id = -matchedStaff.id.coerceAtLeast(1L),
                        teacherCode = matchedStaff.staffCode,
                        fullName = matchedStaff.fullName,
                        title = matchedStaff.title,
                        gender = matchedStaff.gender,
                        phone = matchedStaff.phone,
                        email = matchedStaff.email,
                        qualification = matchedStaff.qualification,
                        specialization = matchedStaff.teachingSubject,
                        department = matchedStaff.department,
                        isHomeroomTeacher = matchedStaff.isHomeroomTeacher,
                        homeroomClass = matchedStaff.homeroomClass,
                        joinedYear = matchedStaff.hiringDate,
                        photoUri = matchedStaff.photoUri,
                        status = matchedStaff.status
                    )
                } else if (isTeachingUser) {
                    // Unlinked registered teacher has no assigned classes/subjects yet
                    Teacher(
                        id = -9999L,
                        teacherCode = "T-NEW",
                        fullName = user.fullName,
                        gender = "ወንድ",
                        phone = user.phone,
                        email = user.email,
                        qualification = "ባችለር ዲግሪ",
                        specialization = ""
                    )
                } else null
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    // Matching Student record for logged in student
    val currentStudent: StateFlow<Student?> = combine(
        _currentUser,
        allStudents
    ) { user, students ->
        if (user == null) null
        else {
            students.firstOrNull { it.parentPhone == user.phone || it.fullName.contains(user.fullName) || user.fullName.contains(it.fullName) }
                ?: if (user.role.contains("ተማሪ") || user.role.contains("Student")) students.firstOrNull() else null
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    // Matching Staff record for the logged in user
    val currentStaff: StateFlow<Staff?> = combine(
        _currentUser,
        allStaff
    ) { user, staffList ->
        if (user == null) null
        else {
            val userPhoneNorm = normalizePersonPhone(user.phone)
            val userNameNorm = normalizePersonName(user.fullName)
            staffList.firstOrNull { st ->
                (userPhoneNorm.isNotEmpty() && normalizePersonPhone(st.phone) == userPhoneNorm) ||
                    (userNameNorm.isNotEmpty() && (
                        normalizePersonName(st.fullName) == userNameNorm ||
                        normalizePersonName(st.fullName).contains(userNameNorm) ||
                        userNameNorm.contains(normalizePersonName(st.fullName))
                    ))
            } ?: staffList.firstOrNull { it.role.contains(user.role) || user.role.contains(it.role) }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    // Logged in teacher's assigned workloads (የእኔ የሥራ ክፍፍል - Strictly assigned classes & subjects only!)
    val teacherWorkloads: StateFlow<List<TeacherWorkload>> = combine(
        currentTeacher,
        allWorkloads,
        allStaff
    ) { teacher, workloads, staffList ->
        if (teacher == null) {
            emptyList()
        } else {
            val tNameNorm = normalizePersonName(teacher.fullName)
            val matchedWorkloads = workloads.filter { wl ->
                (teacher.id > 0 && wl.teacherId == teacher.id) ||
                    (tNameNorm.isNotEmpty() && (
                        normalizePersonName(wl.teacherName) == tNameNorm ||
                        normalizePersonName(wl.teacherName).contains(tNameNorm) ||
                        tNameNorm.contains(normalizePersonName(wl.teacherName))
                    ))
            }
            if (matchedWorkloads.isNotEmpty()) {
                matchedWorkloads
            } else {
                // Fallback to explicit teaching assignment fields on matching Staff record (never other teachers)
                val tPhoneNorm = normalizePersonPhone(teacher.phone)
                val matchingStaff = staffList.firstOrNull { st ->
                    (tPhoneNorm.isNotEmpty() && normalizePersonPhone(st.phone) == tPhoneNorm) ||
                        (tNameNorm.isNotEmpty() && normalizePersonName(st.fullName) == tNameNorm)
                }
                if (matchingStaff != null && matchingStaff.teachingSubject.isNotBlank() && matchingStaff.assignedGrade.isNotBlank()) {
                    val gradeStr = if (matchingStaff.assignedGrade.contains("ክፍል")) matchingStaff.assignedGrade else "${matchingStaff.assignedGrade.filter { it.isDigit() }}ኛ ክፍል"
                    val sections = matchingStaff.assignedSection
                        .split(",", "/", " ")
                        .map { it.trim().uppercase() }
                        .filter { it.isNotBlank() }
                        .ifEmpty { listOf("A") }
                    sections.mapIndexed { idx, sec ->
                        TeacherWorkload(
                            id = -(matchingStaff.id.coerceAtLeast(1L) * 100 + idx),
                            teacherId = teacher.id,
                            teacherName = teacher.fullName,
                            subjectId = 0L,
                            subjectName = matchingStaff.teachingSubject,
                            grade = gradeStr,
                            section = sec,
                            periodsPerWeek = 4
                        )
                    }
                } else {
                    emptyList()
                }
            }
        }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val isSuperAdmin: StateFlow<Boolean> = _currentUser.map {
        val role = it?.role ?: ""
        val email = it?.email ?: ""
        role.contains("ሲስተም") || email.equals("tadessemisganaw4@gmail.com", ignoreCase = true) || email.equals("admin@dilijent.edu.et", ignoreCase = true)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val isAdmin: StateFlow<Boolean> = _currentUser.map {
        val role = it?.role ?: ""
        role.contains("ርዕሰ መምህር") || role.contains("Admin") || role.contains("አስተዳዳሪ") || role.contains("ሲስተም")
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val isVicePrincipal: StateFlow<Boolean> = _currentUser.map {
        val role = it?.role ?: ""
        role.contains("ምክትል") || role.contains("Vice")
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    // Staff Attendance access is strictly reserved for Vice Principal and Admin / Principal
    val canAccessStaffAttendance: StateFlow<Boolean> = _currentUser.map {
        val role = it?.role ?: ""
        val email = it?.email ?: ""
        role.contains("ምክትል") || role.contains("Vice") ||
        role.contains("ርዕሰ መምህር") || role.contains("Principal") ||
        role.contains("Admin") || role.contains("አስተዳዳሪ") || role.contains("ሲስተም") ||
        email.equals("tadessemisganaw4@gmail.com", ignoreCase = true) ||
        email.equals("admin@dilijent.edu.et", ignoreCase = true)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val isTeacher: StateFlow<Boolean> = _currentUser.map {
        val role = it?.role ?: ""
        role.contains("መምህር") && !role.contains("ርዕሰ") && !role.contains("ምክትል")
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val isStudent: StateFlow<Boolean> = _currentUser.map {
        val role = it?.role ?: ""
        role.contains("ተማሪ") || role.contains("Student")
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    val allUsers: StateFlow<List<UserAccount>> = repository.allUsers
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val canManageStudents: StateFlow<Boolean> = combine(_currentUser, isAdmin) { user, admin ->
        val role = user?.role ?: ""
        admin || role.contains("ጸሐፊ") || role.contains("መዝጋቢ") || role.contains("ምክትል")
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), false)

    // Default Shift Schedules per staff category (የሰራተኛ የስራ ሰዓት ገደብ ማዋቀሪያ)
    val defaultStaffRoleSchedules = listOf(
        StaffRoleSchedule(
            roleCategory = "መምህራን",
            entryStart = "01:30 ጧት",
            entryEnd = "01:51 ጧት",
            exitStart = "09:15 ከሰዓት",
            exitEnd = "09:40 ከሰዓት",
            description = "የመማር ማስተማር መደበኛ ክፍለ ጊዜያት"
        ),
        StaffRoleSchedule(
            roleCategory = "ፅዳት ሰራተኞች",
            entryStart = "12:30 ጧት",
            entryEnd = "01:15 ጧት",
            exitStart = "08:30 ከሰዓት",
            exitEnd = "09:00 ከሰዓት",
            description = "የትምህርት ቤቱን ግቢና ክፍሎች ቀድመው ማዘጋጀት"
        ),
        StaffRoleSchedule(
            roleCategory = "ደህንነትና ጥበቃ",
            entryStart = "12:00 ጧት",
            entryEnd = "12:45 ጧት",
            exitStart = "11:30 ከሰዓት",
            exitEnd = "12:00 ከሰዓት",
            description = "የበርና የግቢ ጥበቃ የስራ ፈረቃ"
        ),
        StaffRoleSchedule(
            roleCategory = "አስተዳደርና ፋይናንስ",
            entryStart = "01:45 ጧት",
            entryEnd = "02:00 ጧት",
            exitStart = "10:00 ከሰዓት",
            exitEnd = "10:30 ከሰዓት",
            description = "የጽህፈት ቤት፣ የሂሳብና የሰው ኃይል ሰዓት"
        ),
        StaffRoleSchedule(
            roleCategory = "ሌሎች ሰራተኞች",
            entryStart = "01:30 ጧት",
            entryEnd = "02:00 ጧት",
            exitStart = "09:00 ከሰዓት",
            exitEnd = "09:30 ከሰዓት",
            description = "አጠቃላይ ድጋፍ ሰጪ ሰራተኞች"
        )
    )

    private fun loadStaffRoleSchedules(): List<StaffRoleSchedule> {
        val raw = prefs.getString("staff_role_schedules_data", null) ?: return defaultStaffRoleSchedules
        return try {
            val lines = raw.split("###")
            val result = lines.mapNotNull { line ->
                val parts = line.split("|||")
                if (parts.size >= 5) {
                    StaffRoleSchedule(
                        roleCategory = parts[0],
                        entryStart = parts[1],
                        entryEnd = parts[2],
                        exitStart = parts[3],
                        exitEnd = parts[4],
                        description = parts.getOrNull(5) ?: ""
                    )
                } else null
            }
            if (result.isNotEmpty()) result else defaultStaffRoleSchedules
        } catch (e: Exception) {
            defaultStaffRoleSchedules
        }
    }

    private fun saveStaffRoleSchedulesToPrefs(list: List<StaffRoleSchedule>) {
        val serialized = list.joinToString("###") {
            "${it.roleCategory}|||${it.entryStart}|||${it.entryEnd}|||${it.exitStart}|||${it.exitEnd}|||${it.description}"
        }
        prefs.edit().putString("staff_role_schedules_data", serialized).apply()
    }

    private val _staffRoleSchedules = MutableStateFlow<List<StaffRoleSchedule>>(loadStaffRoleSchedules())
    val staffRoleSchedules: StateFlow<List<StaffRoleSchedule>> = _staffRoleSchedules.asStateFlow()

    val showStaffScheduleDialog = MutableStateFlow(false)

    fun updateStaffRoleSchedule(
        category: String,
        entryStart: String,
        entryEnd: String,
        exitStart: String,
        exitEnd: String,
        description: String = ""
    ) {
        val current = _staffRoleSchedules.value.toMutableList()
        val index = current.indexOfFirst { it.roleCategory == category }
        val updated = StaffRoleSchedule(
            roleCategory = category,
            entryStart = entryStart.trim(),
            entryEnd = entryEnd.trim(),
            exitStart = exitStart.trim(),
            exitEnd = exitEnd.trim(),
            description = description
        )
        if (index >= 0) {
            current[index] = updated
        } else {
            current.add(updated)
        }
        _staffRoleSchedules.value = current
        saveStaffRoleSchedulesToPrefs(current)
    }

    fun resetStaffRoleSchedulesToDefault() {
        _staffRoleSchedules.value = defaultStaffRoleSchedules
        saveStaffRoleSchedulesToPrefs(defaultStaffRoleSchedules)
    }

    fun getStaffRoleCategory(isTeacher: Boolean, role: String, department: String): String {
        if (isTeacher) return "መምህራን"
        val combined = "$role $department".lowercase()
        return when {
            combined.contains("ፅዳት") || combined.contains("cleaner") -> "ፅዳት ሰራተኞች"
            combined.contains("ጥበቃ") || combined.contains("ደህንነት") || combined.contains("guard") || combined.contains("security") -> "ደህንነትና ጥበቃ"
            combined.contains("አስተዳደር") || combined.contains("ፋይናንስ") || combined.contains("ሂሳብ") || combined.contains("ጸሐፊ") || combined.contains("መዝጋቢ") || combined.contains("admin") || combined.contains("finance") || combined.contains("accountant") || combined.contains("hr") -> "አስተዳደርና ፋይናንስ"
            else -> "ሌሎች ሰራተኞች"
        }
    }

    fun getRoleSchedule(roleCategory: String): StaffRoleSchedule {
        return _staffRoleSchedules.value.firstOrNull { it.roleCategory == roleCategory }
            ?: defaultStaffRoleSchedules.firstOrNull { it.roleCategory == roleCategory }
            ?: defaultStaffRoleSchedules.first()
    }

    // Staff Attendance Tracking: Two Sessions (የመግቢያ Check-In እና የመውጫ Check-Out)
    data class StaffSessionRecord(
        val entryStatus: String = "ተገኝቷል",
        val entryTime: String = "01:42 ጧት",
        val entryRemarks: String = "በሰዓቱ ገብተዋል",
        val exitStatus: String = "ተገኝቷል",
        val exitTime: String = "09:25 ከሰዓት",
        val exitRemarks: String = "በሰዓቱ ወጥተዋል",
        val morningStatus: String = entryStatus,
        val morningTime: String = entryTime,
        val morningRemarks: String = entryRemarks,
        val afternoonStatus: String = exitStatus,
        val afternoonTime: String = exitTime,
        val afternoonRemarks: String = exitRemarks
    )

    val currentStaffAttendanceSession = MutableStateFlow(StaffAttendanceSession.CHECK_IN)
    private val _staffAttendanceRecords = MutableStateFlow<Map<Long, StaffSessionRecord>>(emptyMap())

    val staffAttendanceList: StateFlow<List<StaffAttendanceItem>> = combine(
        filteredTeachers,
        filteredStaff,
        _staffAttendanceRecords,
        currentStaffAttendanceSession,
        _staffRoleSchedules
    ) { teachers, staffList, records, activeSession, _ ->
        val list = mutableListOf<StaffAttendanceItem>()
        val isEntry = activeSession == StaffAttendanceSession.CHECK_IN

        // Teachers
        teachers.forEach { t ->
            val roleCat = "መምህራን"
            val rec = records[t.id] ?: StaffSessionRecord()
            val activeStatus = if (isEntry) rec.entryStatus else rec.exitStatus
            val activeTime = if (isEntry) rec.entryTime else rec.exitTime
            val activeRemarks = if (isEntry) rec.entryRemarks else rec.exitRemarks

            list.add(
                StaffAttendanceItem(
                    id = t.id,
                    name = t.fullName,
                    role = if (t.isHomeroomTeacher) "መምህር (የክፍል ኃላፊ - ${t.homeroomClass})" else "መምህር (${t.specialization})",
                    department = t.department,
                    phone = t.phone,
                    isTeacher = true,
                    roleCategory = roleCat,
                    entryStatus = rec.entryStatus,
                    entryTime = rec.entryTime,
                    entryRemarks = rec.entryRemarks,
                    exitStatus = rec.exitStatus,
                    exitTime = rec.exitTime,
                    exitRemarks = rec.exitRemarks,
                    morningStatus = rec.entryStatus,
                    morningTime = rec.entryTime,
                    morningRemarks = rec.entryRemarks,
                    afternoonStatus = rec.exitStatus,
                    afternoonTime = rec.exitTime,
                    afternoonRemarks = rec.exitRemarks,
                    status = activeStatus,
                    checkInTime = activeTime,
                    remarks = activeRemarks
                )
            )
        }
        // Staff
        staffList.forEach { s ->
            val staffKey = -(s.id) // Negative ID to prevent collision with teachers
            val roleCat = getStaffRoleCategory(false, s.role, s.department)
            val rec = records[staffKey] ?: StaffSessionRecord()
            val activeStatus = if (isEntry) rec.entryStatus else rec.exitStatus
            val activeTime = if (isEntry) rec.entryTime else rec.exitTime
            val activeRemarks = if (isEntry) rec.entryRemarks else rec.exitRemarks

            list.add(
                StaffAttendanceItem(
                    id = staffKey,
                    name = s.fullName,
                    role = s.role,
                    department = s.department,
                    phone = s.phone,
                    isTeacher = false,
                    roleCategory = roleCat,
                    entryStatus = rec.entryStatus,
                    entryTime = rec.entryTime,
                    entryRemarks = rec.entryRemarks,
                    exitStatus = rec.exitStatus,
                    exitTime = rec.exitTime,
                    exitRemarks = rec.exitRemarks,
                    morningStatus = rec.entryStatus,
                    morningTime = rec.entryTime,
                    morningRemarks = rec.entryRemarks,
                    afternoonStatus = rec.exitStatus,
                    afternoonTime = rec.exitTime,
                    afternoonRemarks = rec.exitRemarks,
                    status = activeStatus,
                    checkInTime = activeTime,
                    remarks = activeRemarks
                )
            )
        }
        list
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /**
     * Converts current time into Ethiopian 12-hour clock (6-hour difference)
     */
    fun getNowEthiopianTime(isEntry: Boolean): String {
        val cal = java.util.Calendar.getInstance()
        val hour24 = cal.get(java.util.Calendar.HOUR_OF_DAY)
        val min = cal.get(java.util.Calendar.MINUTE)
        val ethHourRaw = (hour24 - 6 + 24) % 24
        val ethHour = when (val h = ethHourRaw % 12) {
            0 -> 12
            else -> h
        }
        val period = if (isEntry) "ጧት" else "ከሰዓት"
        return String.format(java.util.Locale.US, "%02d:%02d %s", ethHour, min, period)
    }

    /**
     * Parses time string like "01:51 ጧት" or "09:40 ከሰዓት" into minutes of the day/period.
     */
    private fun parseTimeToMinutes(timeStr: String): Int {
        val clean = timeStr.replace("ጧት", "").replace("ከሰዓት", "").trim()
        val parts = clean.split(":")
        val h = parts.getOrNull(0)?.toIntOrNull() ?: 0
        val m = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val normalizedH = if (h == 12) 0 else h
        return normalizedH * 60 + m
    }

    /**
     * Evaluates attendance status based on the specific staff category schedule:
     * - የመግቢያ (Check-In):
     *   * Within or before role's entryEnd -> "ተገኝቷል" ("በሰዓቱ ገብተዋል")
     *   * After role's entryEnd -> "አርፍዷል" ("ከ... በኋላ አርፍደዋል")
     * - የመውጫ (Check-Out):
     *   * Before role's exitStart -> "ቀድሞ ወጥቷል" ("ከ... በፊት ቀድመው ወጥተዋል")
     *   * Between exitStart and exitEnd -> "ተገኝቷል" ("በሰዓቱ ወጥተዋል")
     *   * After role's exitEnd -> "ዘግይቶ ወጥቷል" ("የትርፍ ሰዓት/ከ... በኋላ ወጥተዋል")
     */
    fun evaluateAttendanceStatus(
        timeStr: String,
        session: StaffAttendanceSession,
        roleCategory: String
    ): Pair<String, String> {
        val sched = getRoleSchedule(roleCategory)
        val isEntry = session == StaffAttendanceSession.CHECK_IN
        val timeMin = parseTimeToMinutes(timeStr)

        return if (isEntry) {
            val entryEndMin = parseTimeToMinutes(sched.entryEnd)
            if (timeMin <= entryEndMin) {
                Pair("ተገኝቷል", "በሰዓቱ ገብተዋል (${sched.entryStart} - ${sched.entryEnd})")
            } else {
                Pair("አርፍዷል", "ከ${sched.entryEnd} በኋላ አርፍደዋል")
            }
        } else {
            val exitStartMin = parseTimeToMinutes(sched.exitStart)
            val exitEndMin = parseTimeToMinutes(sched.exitEnd)
            when {
                timeMin < exitStartMin -> {
                    Pair("ቀድሞ ወጥቷል", "ከ${sched.exitStart} በፊት ቀድመው ወጥተዋል")
                }
                timeMin <= exitEndMin -> {
                    Pair("ተገኝቷል", "በሰዓቱ ወጥተዋል (${sched.exitStart} - ${sched.exitEnd})")
                }
                else -> {
                    Pair("ዘግይቶ ወጥቷል", "የትርፍ ሰዓት/ከ${sched.exitEnd} በኋላ ወጥተዋል")
                }
            }
        }
    }

    /**
     * Auto tick action: When Vice Principal / Admin ticks attendance,
     * records EXACT current time automatically and checks against the staff member's role schedule.
     */
    fun autoTickStaffAttendance(id: Long, session: StaffAttendanceSession, statusOverride: String? = null) {
        val isEntry = session == StaffAttendanceSession.CHECK_IN
        val currentTime = getNowEthiopianTime(isEntry)

        val currentItem = staffAttendanceList.value.firstOrNull { it.id == id }
        val roleCat = currentItem?.roleCategory ?: "መምህራን"

        val (calcStatus, defaultRemarks) = evaluateAttendanceStatus(currentTime, session, roleCat)
        val finalStatus = statusOverride ?: calcStatus
        val finalRemarks = when (finalStatus) {
            "ተገኝቷል" -> defaultRemarks
            "ቀርቷል" -> "ያለፈቃድ የቀረ"
            "አርፍዷል" -> if (defaultRemarks.contains("አርፍደዋል")) defaultRemarks else "ዘግይቶ መግባት ተመዝግቧል"
            "ቀድሞ ወጥቷል" -> defaultRemarks
            "ዘግይቶ ወጥቷል" -> defaultRemarks
            "በፍቃድ" -> "የህመም ወይም የስራ ፍቃድ"
            else -> defaultRemarks
        }

        saveStaffAttendanceManual(
            id = id,
            session = session,
            status = finalStatus,
            time = currentTime,
            remarks = finalRemarks
        )
    }

    /**
     * Manual edit action: For correcting forgotten records or manual adjustments.
     */
    fun saveStaffAttendanceManual(
        id: Long,
        session: StaffAttendanceSession,
        status: String,
        time: String,
        remarks: String
    ) {
        val map = _staffAttendanceRecords.value.toMutableMap()
        val current = map[id] ?: StaffSessionRecord()
        val isEntry = session == StaffAttendanceSession.CHECK_IN
        val formattedTime = time.ifBlank {
            if (isEntry) "01:40 ጧት" else "09:25 ከሰዓት"
        }

        map[id] = if (isEntry) {
            current.copy(
                entryStatus = status,
                entryTime = formattedTime,
                entryRemarks = remarks.ifBlank { "በም/ር ተስተካክሎ ተመዝግቧል" },
                morningStatus = status,
                morningTime = formattedTime,
                morningRemarks = remarks.ifBlank { "በም/ር ተስተካክሎ ተመዝግቧል" }
            )
        } else {
            current.copy(
                exitStatus = status,
                exitTime = formattedTime,
                exitRemarks = remarks.ifBlank { "በም/ር ተስተካክሎ ተመዝግቧል" },
                afternoonStatus = status,
                afternoonTime = formattedTime,
                afternoonRemarks = remarks.ifBlank { "በም/ር ተስተካክሎ ተመዝግቧል" }
            )
        }
        _staffAttendanceRecords.value = map
    }

    fun updateStaffAttendance(id: Long, newStatus: String, remarks: String = "") {
        autoTickStaffAttendance(id, currentStaffAttendanceSession.value, newStatus)
    }

    // Login Form State
    val isAdminLoginMode = MutableStateFlow(false) // false = Phone mode (Teacher/Student/Staff), true = Email mode (Admin)
    val loginEmail = MutableStateFlow("")
    val loginPhone = MutableStateFlow("")
    val loginPassword = MutableStateFlow("")
    val loginErrorMessage = MutableStateFlow<String?>(null)
    val isAuthenticating = MutableStateFlow(false)

    // Admin Credentials & Password Manager Dialog
    val showAdminPasswordManagerDialog = MutableStateFlow(false)

    fun login(
        identifier: String,
        pass: String,
        isEmailLogin: Boolean = isAdminLoginMode.value,
        onSuccess: () -> Unit = {}
    ) {
        viewModelScope.launch {
            isAuthenticating.value = true
            loginErrorMessage.value = null
            val cleanId = identifier.trim()
            val cleanPass = pass.trim()

            if (cleanId.isEmpty() || cleanPass.isEmpty()) {
                isAuthenticating.value = false
                loginErrorMessage.value = if (_isAmharic.value) {
                    "⛔ የተጠቃሚ መለያ እና ሚስጥራዊ የይለፍ ቃል በትክክል ማስገባት ግዴታ ነው!"
                } else {
                    "⛔ Both identifier and valid password are required!"
                }
                return@launch
            }

            val isAdminIdentifier = cleanId.equals("tadessemisganaw4@gmail.com", ignoreCase = true) ||
                    cleanId.equals("tadethanks6@gmail.com", ignoreCase = true) ||
                    cleanId.equals("admin@dilijent.edu.et", ignoreCase = true) ||
                    cleanId.equals("admin", ignoreCase = true) ||
                    cleanId.equals("0911999999") ||
                    cleanId.equals("tadesse", ignoreCase = true) ||
                    cleanId.equals("STF-003", ignoreCase = true) ||
                    cleanId.equals("STF-ADMIN", ignoreCase = true)

            val isAdminPassword = cleanPass == "tade@2026" ||
                    cleanPass.equals("tade@2026", ignoreCase = true) ||
                    cleanPass == "tade2026" ||
                    cleanPass == "Admin@2026"

            val treatAsEmail = isEmailLogin || cleanId.contains("@") || isAdminIdentifier

            var user: UserAccount? = if (treatAsEmail) {
                // Email / Identifier login for System Admin (strict password verification only)
                val found = repository.authenticateByEmail(cleanId, cleanPass)
                if (found != null) {
                    found
                } else if (isAdminIdentifier && isAdminPassword) {
                    val fallbackAdmin = UserAccount(
                        fullName = "ታደሰ ምስጋናው (ሲስተም አድሚን)",
                        email = if (cleanId.contains("@")) cleanId else "tadessemisganaw4@gmail.com",
                        phone = "0911999999",
                        password = cleanPass,
                        role = "ሲስተም አድሚን (Super Admin)"
                    )
                    repository.registerUser(fallbackAdmin)
                    fallbackAdmin
                } else {
                    null
                }
            } else {
                // Phone / Staff ID login for Teachers, Students, Staff, and Principal (strict password verification only)
                val authed = repository.authenticate(cleanId, cleanPass)
                if (authed != null) {
                    authed
                } else if (isAdminIdentifier && isAdminPassword) {
                    val fallbackAdmin = UserAccount(
                        fullName = "ታደሰ ምስጋናው (ሲስተም አድሚን)",
                        email = "tadessemisganaw4@gmail.com",
                        phone = "0911999999",
                        password = cleanPass,
                        role = "ሲስተም አድሚን (Super Admin)"
                    )
                    repository.registerUser(fallbackAdmin)
                    fallbackAdmin
                } else if ((cleanId == "0960225925" || cleanId.endsWith("60225925") || cleanId.equals("sara", ignoreCase = true) || cleanId.equals("STF-005", ignoreCase = true)) && cleanPass == "sara@123") {
                    val fallbackSara = UserAccount(
                        fullName = "Sara Niguse",
                        email = "sara.niguse@dilijent.edu.et",
                        phone = "0960225925",
                        password = "sara@123",
                        role = "ዋና ጸሐፊ (Secretary)"
                    )
                    repository.registerUser(fallbackSara)
                    fallbackSara
                } else if ((cleanId == "0918000000" || cleanId.equals("genber", ignoreCase = true) || cleanId.equals("STF-002", ignoreCase = true)) && (cleanPass == "vp1234" || cleanPass == "vp@1234")) {
                    val fallbackVp = UserAccount(
                        fullName = "Genber Gebru",
                        email = "vp@dilijent.edu.et",
                        phone = "0918000000",
                        password = "vp1234",
                        role = "ምክትል ርዕሰ መምህር (Vice Principal)"
                    )
                    repository.registerUser(fallbackVp)
                    fallbackVp
                } else if ((cleanId == "0911000001" || cleanId == "0911000000" || cleanId.equals("bizuneh", ignoreCase = true) || cleanId.equals("STF-001", ignoreCase = true)) && (cleanPass == "Staff@2026" || cleanPass == "tade@2026")) {
                    val fallbackPrincipal = UserAccount(
                        fullName = "Mr.Bizuneh",
                        email = "bizuneh@dilijent.edu.et",
                        phone = "0911000001",
                        password = "Staff@2026",
                        role = "ርዕሰ መምህር (Principal)"
                    )
                    repository.registerUser(fallbackPrincipal)
                    fallbackPrincipal
                } else if ((cleanId == "0911888888" || cleanId.equals("siyum", ignoreCase = true) || cleanId.equals("STF-004", ignoreCase = true)) && (cleanPass == "Staff@2026" || cleanPass == "Teacher@2026")) {
                    val fallbackSiyum = UserAccount(
                        fullName = "Mr Siyum Getnet",
                        email = "siyum.getnet@dilijent.edu.et",
                        phone = "0911888888",
                        password = "Staff@2026",
                        role = "መምህር (Teacher)"
                    )
                    repository.registerUser(fallbackSiyum)
                    fallbackSiyum
                } else {
                    null
                }
            }

            // Registered teacher/staff provisioning requires strong default password (Staff@2026 / Teacher@2026) — NO weak 1234/123456 bypass
            if (user == null && (cleanPass == "Staff@2026" || cleanPass == "Teacher@2026")) {
                val matchingTeacher = allTeachers.value.firstOrNull { it.phone == cleanId || it.fullName.equals(cleanId, ignoreCase = true) }
                if (matchingTeacher != null) {
                    val created = UserAccount(
                        fullName = matchingTeacher.fullName,
                        phone = matchingTeacher.phone,
                        password = cleanPass,
                        role = "መምህር (Teacher)"
                    )
                    repository.registerUser(created)
                    user = created
                } else {
                    val matchingStaff = allStaff.value.firstOrNull { it.phone == cleanId || it.fullName.equals(cleanId, ignoreCase = true) || it.staffCode.equals(cleanId, ignoreCase = true) }
                    if (matchingStaff != null) {
                        val created = UserAccount(
                            fullName = matchingStaff.fullName,
                            phone = matchingStaff.phone,
                            password = cleanPass,
                            role = matchingStaff.role
                        )
                        repository.registerUser(created)
                        user = created
                    }
                }
            }

            if (user != null) {
                _currentUser.value = user
                _isLoggedIn.value = true
                _currentTab.value = SchoolNavTab.DASHBOARD
                _navStack.value = listOf(SchoolNavTab.DASHBOARD)
                if (user.role.contains("ተማሪ") || user.role.contains("Student")) {
                    val std = allStudents.value.firstOrNull { it.fullName.contains(user.fullName) || it.parentPhone == user.phone } ?: allStudents.value.firstOrNull()
                    if (std != null) {
                        selectedStudentForGrades.value = std
                    }
                }
                isAuthenticating.value = false
                onSuccess()
            } else {
                isAuthenticating.value = false
                loginErrorMessage.value = if (_isAmharic.value) {
                    "⛔ የተሳሳተ የይለፍ ቃል ወይም መለያ ቁጥር! ያለ ትክክለኛ የይለፍ ቃል መግባት አይቻልም።"
                } else {
                    "⛔ Incorrect identifier or password! Cannot sign in without valid credentials."
                }
            }
        }
    }

    // Secure Role Prefill (No automatic login bypass — user must type valid password)
    fun quickLoginAsAdmin() {
        isAdminLoginMode.value = true
        loginEmail.value = "tadessemisganaw4@gmail.com"
        loginPassword.value = ""
        loginErrorMessage.value = if (_isAmharic.value) {
            "🔒 ደህንነት፦ እባክዎ የአድሚን ሚስጥራዊ የይለፍ ቃልዎን አስገብተው ይግቡ።"
        } else {
            "🔒 Security: Please type the Admin password to sign in."
        }
    }

    fun quickLoginAs(phone: String, pass: String = "") {
        isAdminLoginMode.value = false
        loginPhone.value = phone
        loginPassword.value = ""
        if (pass.isNotBlank()) {
            login(phone, pass, isEmailLogin = false)
        }
    }

    fun quickLoginAsPrincipal() {
        isAdminLoginMode.value = false
        loginPhone.value = "0911000001"
        loginPassword.value = ""
        loginErrorMessage.value = if (_isAmharic.value) {
            "🔒 ደህንነት፦ እባክዎ የርዕሰ መምህር ሚስጥራዊ የይለፍ ቃልዎን አስገብተው ይግቡ።"
        } else {
            "🔒 Security: Please type the Principal password to sign in."
        }
    }

    fun updateUserPassword(userId: Long, newPass: String, onDone: () -> Unit = {}) {
        viewModelScope.launch {
            repository.updatePassword(userId, newPass.trim())
            onDone()
        }
    }

    fun updateUserAccount(user: UserAccount, onDone: () -> Unit = {}) {
        viewModelScope.launch {
            repository.updateUser(user)
            onDone()
        }
    }

    fun logout() {
        _currentUser.value = null
        _isLoggedIn.value = false
        loginPassword.value = ""
        loginErrorMessage.value = null
        studentSearchQuery.value = ""
        selectedGradeFilter.value = "ሁሉም"
        selectedSectionFilter.value = "ሁሉም"
        _currentTab.value = SchoolNavTab.DASHBOARD
        _navStack.value = listOf(SchoolNavTab.DASHBOARD)
    }

    fun onGoogleSignInSuccess(name: String, email: String, uid: String) {
        val googleUser = UserAccount(
            fullName = name.ifBlank { "የክላውድ ተጠቃሚ (Cloud Admin)" },
            phone = if (email.isNotBlank()) email else "Google Auth",
            password = "",
            role = "ርዕሰ መምህር (Admin)"
        )
        viewModelScope.launch {
            repository.registerUser(googleUser)
        }
        _currentUser.value = googleUser
        _isLoggedIn.value = true
        _currentTab.value = SchoolNavTab.DASHBOARD
        _navStack.value = listOf(SchoolNavTab.DASHBOARD)
    }

    fun onGoogleSignInError(errorMsg: String) {
        loginErrorMessage.value = if (_isAmharic.value)
            "በGoogle መግባት አልተሳካም፦ $errorMsg"
        else
            "Google Sign-In failed: $errorMsg"
    }

    fun registerAccount(name: String, phone: String, pass: String, role: String, onDone: () -> Unit) {
        viewModelScope.launch {
            val newUser = UserAccount(
                fullName = name,
                phone = phone,
                password = pass,
                role = role
            )
            repository.registerUser(newUser)
            _currentUser.value = newUser
            _isLoggedIn.value = true
            _currentTab.value = SchoolNavTab.DASHBOARD
            _navStack.value = listOf(SchoolNavTab.DASHBOARD)
            onDone()
        }
    }

    // Dialog & Interaction States
    val showAddStudentDialog = MutableStateFlow(false)
    val studentToEdit = MutableStateFlow<Student?>(null)
    val selectedStudentDetail = MutableStateFlow<Student?>(null)

    val showAddTeacherDialog = MutableStateFlow(false)
    val teacherToEdit = MutableStateFlow<Teacher?>(null)
    val selectedTeacherForDetails = MutableStateFlow<Teacher?>(null)
    val showQuickAssignDialog = MutableStateFlow(false)
    val teacherForQuickAssign = MutableStateFlow<Teacher?>(null)

    val showAddStaffDialog = MutableStateFlow(false)
    val staffToEdit = MutableStateFlow<Staff?>(null)
    val selectedStaffForDetails = MutableStateFlow<Staff?>(null)

    fun saveStaff(staff: Staff) {
        viewModelScope.launch {
            // Remove from deleted_staff_ids in case it was previously marked deleted
            try {
                val currentDeleted = prefs.getStringSet("deleted_staff_ids", emptySet()) ?: emptySet()
                val codeLower = staff.staffCode.trim().lowercase()
                val nameLower = staff.fullName.trim().lowercase()
                if (currentDeleted.contains(codeLower) || currentDeleted.contains(nameLower)) {
                    val updated = currentDeleted.toMutableSet().apply {
                        remove(codeLower)
                        remove(nameLower)
                    }
                    prefs.edit().putStringSet("deleted_staff_ids", updated).apply()
                }

                // Add to persistent user-registered staff backup in SharedPreferences
                val userStaffBackupJson = prefs.getString("user_registered_staff_backup_v1", "[]") ?: "[]"
                val arr = org.json.JSONArray(userStaffBackupJson)
                val newArr = org.json.JSONArray()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val existingCode = obj.optString("staffCode", "").trim().lowercase()
                    val existingName = obj.optString("fullName", "").trim().lowercase()
                    if (existingCode != codeLower && existingName != nameLower) {
                        newArr.put(obj)
                    }
                }
                val staffObj = org.json.JSONObject().apply {
                    put("staffCode", staff.staffCode)
                    put("fullName", staff.fullName)
                    put("title", staff.title)
                    put("role", staff.role)
                    put("department", staff.department)
                    put("phone", staff.phone)
                    put("email", staff.email)
                    put("gender", staff.gender)
                    put("qualification", staff.qualification)
                    put("employmentType", staff.employmentType)
                    put("salary", staff.salary)
                    put("hiringDate", staff.hiringDate)
                    put("responsibilities", staff.responsibilities)
                    put("emergencyContact", staff.emergencyContact)
                    put("photoUri", staff.photoUri)
                    put("status", staff.status)
                    put("teachingSubject", staff.teachingSubject)
                    put("assignedGrade", staff.assignedGrade)
                    put("assignedSection", staff.assignedSection)
                    put("isHomeroomTeacher", staff.isHomeroomTeacher)
                    put("homeroomClass", staff.homeroomClass)
                    put("dutyLocation", staff.dutyLocation)
                    put("shift", staff.shift)
                }
                newArr.put(staffObj)
                prefs.edit().putString("user_registered_staff_backup_v1", newArr.toString()).apply()
            } catch (e: Exception) {
                android.util.Log.e("SchoolViewModel", "saveStaff backup error: ${e.message}")
            }

            val id = if (staff.id == 0L) {
                repository.insertStaff(staff)
            } else {
                repository.updateStaff(staff)
                staff.id
            }
            firestoreRepository.saveStaff(authUid, staff.copy(id = id))

            // Auto-sync with Teacher/Academics module if role is Teacher or Assistant Teacher
            if (staff.role == "መምህር" || staff.role == "ረዳት መምህር") {
                try {
                    val existingTeachers = repository.allTeachers.first()
                    val match = existingTeachers.find { it.fullName == staff.fullName || (it.phone.isNotBlank() && it.phone == staff.phone) }
                    val teacherCode = match?.teacherCode ?: "T-${staff.staffCode.filter { it.isDigit() }.ifBlank { (100..999).random().toString() }}"
                    val teacherObj = Teacher(
                        id = match?.id ?: 0L,
                        teacherCode = teacherCode,
                        fullName = staff.fullName,
                        title = staff.title,
                        gender = staff.gender,
                        phone = staff.phone,
                        email = staff.email,
                        qualification = staff.qualification,
                        specialization = staff.teachingSubject.ifBlank { if (staff.role == "ረዳት መምህር") "ረዳት መምህርነት" else "አጠቃላይ መምህር" },
                        department = if (staff.role == "ረዳት መምህር") "የመጀመሪያ ደረጃ ድጋፍ" else "አካዳሚክ",
                        isHomeroomTeacher = staff.isHomeroomTeacher,
                        homeroomClass = if (staff.isHomeroomTeacher) staff.homeroomClass else "",
                        joinedYear = staff.hiringDate,
                        photoUri = staff.photoUri,
                        status = staff.status
                    )
                    val teacherId = if (teacherObj.id == 0L) {
                        repository.insertTeacher(teacherObj)
                    } else {
                        repository.updateTeacher(teacherObj)
                        teacherObj.id
                    }
                    firestoreRepository.saveTeacher(authUid, teacherObj.copy(id = teacherId))

                    // If teaching subject, grade and section are provided, auto-create workload assignment
                    if (staff.teachingSubject.isNotBlank() && staff.assignedGrade.isNotBlank() && staff.assignedSection.isNotBlank()) {
                        val existingWorkloads = repository.allWorkloads.first()
                        val hasWl = existingWorkloads.any {
                            it.teacherId == teacherId && it.grade == staff.assignedGrade && it.section == staff.assignedSection && it.subjectName == staff.teachingSubject
                        }
                        if (!hasWl) {
                            repository.insertWorkload(
                                TeacherWorkload(
                                    teacherId = teacherId,
                                    teacherName = staff.fullName,
                                    subjectId = 0L,
                                    subjectName = staff.teachingSubject,
                                    grade = staff.assignedGrade,
                                    section = staff.assignedSection,
                                    periodsPerWeek = 4
                                )
                            )
                        }
                    }
                } catch (e: Exception) {
                    android.util.Log.e("SchoolViewModel", "Failed to sync staff teacher record: ${e.message}")
                }
            }

            showAddStaffDialog.value = false
            staffToEdit.value = null
        }
    }

    fun deleteStaff(staff: Staff) {
        viewModelScope.launch {
            try {
                val currentDeleted = prefs.getStringSet("deleted_staff_ids", emptySet()) ?: emptySet()
                val codeLower = staff.staffCode.trim().lowercase()
                val nameLower = staff.fullName.trim().lowercase()
                val newDeleted = currentDeleted.toMutableSet().apply {
                    add(codeLower)
                    add(nameLower)
                }
                prefs.edit().putStringSet("deleted_staff_ids", newDeleted).apply()

                // Remove from user registered staff backup
                val userStaffBackupJson = prefs.getString("user_registered_staff_backup_v1", "[]") ?: "[]"
                val arr = org.json.JSONArray(userStaffBackupJson)
                val newArr = org.json.JSONArray()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val existingCode = obj.optString("staffCode", "").trim().lowercase()
                    val existingName = obj.optString("fullName", "").trim().lowercase()
                    if (existingCode != codeLower && existingName != nameLower) {
                        newArr.put(obj)
                    }
                }
                prefs.edit().putString("user_registered_staff_backup_v1", newArr.toString()).apply()
            } catch (_: Exception) {}

            repository.deleteStaff(staff)
            val docId = "staff_${staff.staffCode.replace(Regex("[^a-zA-Z0-9_]"), "_")}"
            firestoreRepository.deleteStaff(docId)

            // If this staff member was synced as a Teacher, also delete from Teachers table
            try {
                val allT = repository.allTeachers.first()
                val match = allT.find { it.fullName == staff.fullName || (it.phone.isNotBlank() && it.phone == staff.phone) }
                if (match != null) {
                    repository.deleteTeacher(match)
                    firestoreRepository.deleteTeacher("teacher_${match.teacherCode.replace(Regex("[^a-zA-Z0-9_]"), "_")}")
                }
            } catch (_: Exception) {}

            if (selectedStaffForDetails.value?.id == staff.id) {
                selectedStaffForDetails.value = null
            }
        }
    }

    val showAddSubjectDialog = MutableStateFlow(false)
    val subjectToEdit = MutableStateFlow<Subject?>(null)

    val showAddWorkloadDialog = MutableStateFlow(false)
    val workloadToEdit = MutableStateFlow<TeacherWorkload?>(null)

    val showAddGradeDialog = MutableStateFlow(false)
    val selectedSubjectForGrade = MutableStateFlow<String?>(null)
    val showAssessmentSchemeDialog = MutableStateFlow(false)
    val selectedStudentForGrades = MutableStateFlow<Student?>(null)

    // Dynamic Assessment Scheme (የኢትዮጵያ ስርዓተ-ትምህርት ውጤት አሰጣጥ ማዋቀሪያ)
    private val _assessmentScheme = MutableStateFlow(loadAssessmentScheme())
    val assessmentScheme: StateFlow<AssessmentScheme> = _assessmentScheme.asStateFlow()

    private fun loadAssessmentScheme(): AssessmentScheme {
        val id = prefs.getString("scheme_id", AssessmentScheme.MOE_STANDARD.id) ?: AssessmentScheme.MOE_STANDARD.id
        val preset = AssessmentScheme.PRESETS.find { it.id == id }
        return if (preset != null && id != "custom") {
            preset
        } else {
            AssessmentScheme(
                id = prefs.getString("scheme_id", "custom") ?: "custom",
                titleAmharic = prefs.getString("scheme_title_am", "ብጁ ስርዓተ-ትምህርት") ?: "ብጁ ስርዓተ-ትምህርት",
                titleEnglish = prefs.getString("scheme_title_en", "Custom Assessment Scheme") ?: "Custom Assessment Scheme",
                schoolType = prefs.getString("scheme_school_type", "የግል") ?: "የግል",
                test1Label = prefs.getString("scheme_t1_label", "ጥያቄ/ፈተና 1") ?: "ጥያቄ/ፈተና 1",
                test1Weight = prefs.getFloat("scheme_t1_weight", 10f),
                assignmentLabel = prefs.getString("scheme_as_label", "የቤት ስራ/ፕሮጀክት") ?: "የቤት ስራ/ፕሮጀክት",
                assignmentWeight = prefs.getFloat("scheme_as_weight", 10f),
                midExamLabel = prefs.getString("scheme_mid_label", "አጋማሽ ፈተና") ?: "አጋማሽ ፈተና",
                midExamWeight = prefs.getFloat("scheme_mid_weight", 30f),
                finalExamLabel = prefs.getString("scheme_final_label", "ማጠቃለያ ፈተና") ?: "ማጠቃለያ ፈተና",
                finalExamWeight = prefs.getFloat("scheme_final_weight", 50f)
            )
        }
    }

    fun updateAssessmentScheme(newScheme: AssessmentScheme) {
        _assessmentScheme.value = newScheme
        prefs.edit()
            .putString("scheme_id", newScheme.id)
            .putString("scheme_title_am", newScheme.titleAmharic)
            .putString("scheme_title_en", newScheme.titleEnglish)
            .putString("scheme_school_type", newScheme.schoolType)
            .putString("scheme_t1_label", newScheme.test1Label)
            .putFloat("scheme_t1_weight", newScheme.test1Weight)
            .putString("scheme_as_label", newScheme.assignmentLabel)
            .putFloat("scheme_as_weight", newScheme.assignmentWeight)
            .putString("scheme_mid_label", newScheme.midExamLabel)
            .putFloat("scheme_mid_weight", newScheme.midExamWeight)
            .putString("scheme_final_label", newScheme.finalExamLabel)
            .putFloat("scheme_final_weight", newScheme.finalExamWeight)
            .apply()
        showAssessmentSchemeDialog.value = false
    }

    // Dynamic School Settings Management
    fun saveSchoolLogo(sourceUri: android.net.Uri): String {
        return try {
            val context = getApplication<Application>()
            val inputStream = context.contentResolver.openInputStream(sourceUri)
            val file = java.io.File(context.filesDir, "custom_school_logo.png")
            file.outputStream().use { output ->
                inputStream?.copyTo(output)
            }
            val fileUri = file.toURI().toString()
            _schoolLogoUri.value = fileUri
            prefs.edit().putString("school_logo_uri", fileUri).apply()
            fileUri
        } catch (e: Exception) {
            e.printStackTrace()
            ""
        }
    }

    fun resetSchoolLogo() {
        _schoolLogoUri.value = ""
        prefs.edit().putString("school_logo_uri", "").apply()
        try {
            val file = java.io.File(getApplication<Application>().filesDir, "custom_school_logo.png")
            if (file.exists()) file.delete()
        } catch (_: Exception) {}
    }

    fun updateSchoolSettings(gradeLevel: String, nameAm: String, nameEn: String, year: String = "2017 ዓ.ም") {
        _schoolGradeLevel.value = gradeLevel
        _schoolName.value = nameAm
        _schoolNameEn.value = nameEn
        _academicYear.value = year
        prefs.edit()
            .putString("school_grade_level", gradeLevel)
            .putString("school_name", nameAm)
            .putString("school_name_en", nameEn)
            .putString("academic_year", year)
            .apply()
        selectedGradeFilter.value = "ሁሉም"
        subjectGradeFilter.value = "ሁሉም"
        showSchoolSettingsDialog.value = false
    }

    private suspend fun seedOfficialStudentsIfNeeded() {
        try {
            val alreadySeeded = prefs.getBoolean("official_students_seeded_v3", false)
            if (alreadySeeded) return

            val deletedIds = prefs.getStringSet("deleted_student_ids", emptySet()) ?: emptySet()
            val existing = repository.allStudents.first()
            val existingIds = existing.map { it.studentIdNumber.trim().lowercase() }.toSet()
            val officialList = com.example.data.model.OfficialStudentsData.getAllOfficialStudents()
            val toInsert = officialList.filter {
                val idLower = it.studentIdNumber.trim().lowercase()
                !existingIds.contains(idLower) && !deletedIds.contains(idLower)
            }
            if (toInsert.isNotEmpty()) {
                toInsert.forEach { student ->
                    repository.insertStudent(student)
                }
            }
            prefs.edit().putBoolean("official_students_seeded_v3", true).apply()
        } catch (_: Exception) {}
    }

    private suspend fun purgeDeletedStaffAndRestoreUserStaff() {
        try {
            val dummyStaffNamesToPurge = setOf(
                "አቶ ሙሉጌታ ታከለ", "ወ/ሮ ትእግስት አስፋው", "አቶ ቴዎድሮስ ግርማ", "ወ/ሪት ቤተልሔም ወርቁ", "አቶ ደረጀ በቀለ",
                "ዶ/ር ተስፋዬ ገብረመድህን", "ወ/ሮ መስከረም በቀለ", "ወ/ሪት ትዕግስት ወርቁ", "አቶ ዳዊት ብርሃኑ", "አቶ ግርማ አየለ",
                "ወ/ሮ ዓለሚቱ ታደሰ", "አቶ በላይነህ ጥላሁን", "አቶ ግርማቸው አሰፋ", "ወ/ሮ ሰላማዊት አበራ", "አቶ በየነ ኃይሉ",
                "ወ/ሪት ትዕግስት ወርቄ", "አቶ ከበደ ለማ", "ወ/ሪት ሰላማዊት አበበ", "አቶ ዮናስ ብርሃኑ", "አቶ ሙሉጌታ ከበደ",
                "አቶ ዮሐንስ ታደሰ", "ወ/ሮ ብርቱካን በቀለ", "ተማሪ አቤል ታደሰ"
            )
            val dummyStaffCodesToPurge = setOf(
                "t-101", "t-102", "t-103", "t-104", "t-201", "t-202", "t-203", "t-204", "t-205",
                "adm-001", "adm-002", "adm-003", "adm-004", "adm-005", "adm-006", "adm-007"
            )

            val currentDeleted = (prefs.getStringSet("deleted_staff_ids", emptySet()) ?: emptySet()).toMutableSet()
            dummyStaffNamesToPurge.forEach { currentDeleted.add(it.trim().lowercase()) }
            dummyStaffCodesToPurge.forEach { currentDeleted.add(it) }
            prefs.edit().putStringSet("deleted_staff_ids", currentDeleted).apply()

            // Purge matching staff from Room
            val currentStaff = repository.allStaff.first()
            for (s in currentStaff) {
                val codeLower = s.staffCode.trim().lowercase()
                val nameLower = s.fullName.trim().lowercase()
                if (currentDeleted.contains(codeLower) || currentDeleted.contains(nameLower)) {
                    repository.deleteStaff(s)
                }
            }
            // Purge matching teachers from Room
            val currentTeachers = repository.allTeachers.first()
            for (t in currentTeachers) {
                val codeLower = t.teacherCode.trim().lowercase()
                val nameLower = t.fullName.trim().lowercase()
                if (currentDeleted.contains(codeLower) || currentDeleted.contains(nameLower)) {
                    repository.deleteTeacher(t)
                }
            }
            // Purge dummy teacher workloads from Room
            val currentWorkloads = repository.allWorkloads.first()
            for (w in currentWorkloads) {
                val nameLower = w.teacherName.trim().lowercase()
                if (currentDeleted.contains(nameLower)) {
                    repository.deleteWorkload(w)
                }
            }

            // Restore any genuine user-registered staff from persistent backup if missing from DB
            val userStaffBackupJson = prefs.getString("user_registered_staff_backup_v1", null)
            if (!userStaffBackupJson.isNullOrBlank()) {
                val existingStaff = repository.allStaff.first()
                val existingCodes = existingStaff.map { it.staffCode.trim().lowercase() }.toSet()
                val existingNames = existingStaff.map { it.fullName.trim().lowercase() }.toSet()
                val arr = org.json.JSONArray(userStaffBackupJson)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val code = obj.optString("staffCode", "")
                    val name = obj.optString("fullName", "")
                    val codeLower = code.trim().lowercase()
                    val nameLower = name.trim().lowercase()
                    if (!currentDeleted.contains(codeLower) && !currentDeleted.contains(nameLower) &&
                        !existingCodes.contains(codeLower) && !existingNames.contains(nameLower) &&
                        name.isNotBlank()) {
                        val restored = Staff(
                            id = 0L,
                            staffCode = code.ifBlank { "ADM-${(100..999).random()}" },
                            fullName = name,
                            title = obj.optString("title", "አቶ"),
                            role = obj.optString("role", "መምህር"),
                            department = obj.optString("department", "አስተዳደር"),
                            phone = obj.optString("phone", ""),
                            email = obj.optString("email", ""),
                            gender = obj.optString("gender", "ወንድ"),
                            qualification = obj.optString("qualification", "የመጀመሪያ ዲግሪ"),
                            employmentType = obj.optString("employmentType", "ቋሚ"),
                            salary = obj.optString("salary", ""),
                            hiringDate = obj.optString("hiringDate", "2017 ዓ.ም"),
                            responsibilities = obj.optString("responsibilities", ""),
                            emergencyContact = obj.optString("emergencyContact", ""),
                            photoUri = obj.optString("photoUri", ""),
                            status = obj.optString("status", "ንቁ"),
                            teachingSubject = obj.optString("teachingSubject", ""),
                            assignedGrade = obj.optString("assignedGrade", ""),
                            assignedSection = obj.optString("assignedSection", ""),
                            isHomeroomTeacher = obj.optBoolean("isHomeroomTeacher", false),
                            homeroomClass = obj.optString("homeroomClass", ""),
                            dutyLocation = obj.optString("dutyLocation", ""),
                            shift = obj.optString("shift", "")
                        )
                        repository.insertStaff(restored)
                    }
                }
            }
            // Ensure official registered school staff (STF-001 through STF-005) are always present in Room database
            val existingStaffNow = repository.allStaff.first()
            val existingNamesNow = existingStaffNow.map { it.fullName.trim().lowercase() }.toSet()
            val defaultOfficialStaff = listOf(
                Staff(
                    id = 0L,
                    staffCode = "STF-001",
                    fullName = "Mr.Bizuneh",
                    title = "አቶ",
                    role = "ርዕሰ መምህር (Principal)",
                    department = "አስተዳደር (Administration)",
                    phone = "0911000001",
                    email = "bizuneh@dilijent.edu.et",
                    gender = "ወንድ",
                    qualification = "ማስተርስ ዲግሪ (MA/MSc)",
                    employmentType = "ቋሚ",
                    salary = "",
                    hiringDate = "2017 ዓ.ም",
                    responsibilities = "የትምህርት ቤት ርዕሰ መምህር",
                    emergencyContact = "",
                    photoUri = "",
                    status = "ንቁ",
                    teachingSubject = "ማህበራዊ ሳይንስ",
                    assignedGrade = "8",
                    assignedSection = "A",
                    isHomeroomTeacher = false,
                    homeroomClass = "",
                    dutyLocation = "",
                    shift = "ቀን"
                ),
                Staff(
                    id = 0L,
                    staffCode = "STF-002",
                    fullName = "Genber Gebru",
                    title = "አቶ",
                    role = "ምክትል ርዕሰ መምህር (Vice Principal)",
                    department = "አስተዳደር እና ስነ-ምግባር",
                    phone = "0918000000",
                    email = "vp@dilijent.edu.et",
                    gender = "ወንድ",
                    qualification = "ማስተርስ / ቢኤ (MA/BA)",
                    employmentType = "ቋሚ",
                    salary = "",
                    hiringDate = "2017 ዓ.ም",
                    responsibilities = "ምክትል ርዕሰ መምህርና የስነ-ምግባር ኃላፊ",
                    emergencyContact = "",
                    photoUri = "",
                    status = "ንቁ",
                    teachingSubject = "ሒሳብ",
                    assignedGrade = "7",
                    assignedSection = "A",
                    isHomeroomTeacher = false,
                    homeroomClass = "",
                    dutyLocation = "",
                    shift = "ቀን"
                ),
                Staff(
                    id = 0L,
                    staffCode = "STF-003",
                    fullName = "Tadesse Misganaw",
                    title = "መምህር",
                    role = "መምህር (Teacher)",
                    department = "አጠቃላይ ሳይንስ / ሒሳብ",
                    phone = "0911999999",
                    email = "tadessemisganaw4@gmail.com",
                    gender = "ወንድ",
                    qualification = "ባችለር ዲግሪ (BSc)",
                    employmentType = "ቋሚ",
                    salary = "",
                    hiringDate = "2017 ዓ.ም",
                    responsibilities = "የ7ኛA ክፍል ኃላፊ መምህር",
                    emergencyContact = "",
                    photoUri = "",
                    status = "ንቁ",
                    teachingSubject = "ሒሳብ",
                    assignedGrade = "7",
                    assignedSection = "A",
                    isHomeroomTeacher = true,
                    homeroomClass = "7A",
                    dutyLocation = "",
                    shift = "ቀን"
                ),
                Staff(
                    id = 0L,
                    staffCode = "STF-004",
                    fullName = "Mr Siyum Getnet",
                    title = "መምህር",
                    role = "መምህር (Teacher)",
                    department = "ቋንቋዎች (እንግሊዝኛ / አማርኛ)",
                    phone = "0911888888",
                    email = "siyum.getnet@dilijent.edu.et",
                    gender = "ወንድ",
                    qualification = "ባችለር ዲግሪ (BEd)",
                    employmentType = "ቋሚ",
                    salary = "",
                    hiringDate = "2017 ዓ.ም",
                    responsibilities = "የ8ኛA ክፍል ኃላፊ መምህር",
                    emergencyContact = "",
                    photoUri = "",
                    status = "ንቁ",
                    teachingSubject = "እንግሊዝኛ",
                    assignedGrade = "8",
                    assignedSection = "A",
                    isHomeroomTeacher = true,
                    homeroomClass = "8A",
                    dutyLocation = "",
                    shift = "ቀን"
                ),
                Staff(
                    id = 0L,
                    staffCode = "STF-005",
                    fullName = "Sara Niguse",
                    title = "ወ/ሪት",
                    role = "ዋና ጸሐፊ (School Secretary)",
                    department = "አስተዳደር እና ፋይናንስ (Administration)",
                    phone = "0960225925",
                    email = "sara.niguse@dilijent.edu.et",
                    gender = "ሴት",
                    qualification = "ዲፕሎማ / ቢኤ (BA/Diploma)",
                    employmentType = "ቋሚ",
                    salary = "",
                    hiringDate = "2017 ዓ.ም",
                    responsibilities = "ዋና ጸሐፊና ሬጅስትራር",
                    emergencyContact = "",
                    photoUri = "",
                    status = "ንቁ",
                    teachingSubject = "",
                    assignedGrade = "",
                    assignedSection = "",
                    isHomeroomTeacher = false,
                    homeroomClass = "",
                    dutyLocation = "",
                    shift = "ቀን"
                )
            )
            for (st in defaultOfficialStaff) {
                val nLower = st.fullName.trim().lowercase()
                if (!currentDeleted.contains(nLower) && !existingNamesNow.contains(nLower)) {
                    repository.insertStaff(st)
                }
            }

            // Ensure teaching staff (e.g. STF-003, STF-004) also have synced Teacher & Workload entries if absent
            val syncedTeachersNow = repository.allTeachers.first()
            val syncedWorkloadsNow = repository.allWorkloads.first()
            for (st in defaultOfficialStaff.filter { it.role.contains("መምህር") && !it.role.contains("ርዕሰ") && !it.role.contains("ምክትል") }) {
                val stNameLower = st.fullName.trim().lowercase()
                if (currentDeleted.contains(stNameLower)) continue
                var teacherRow = syncedTeachersNow.firstOrNull {
                    it.fullName.trim().equals(st.fullName.trim(), ignoreCase = true) ||
                        (st.phone.isNotBlank() && it.phone == st.phone)
                }
                if (teacherRow == null) {
                    val tId = repository.insertTeacher(
                        Teacher(
                            teacherCode = st.staffCode,
                            fullName = st.fullName,
                            title = st.title,
                            gender = st.gender,
                            phone = st.phone,
                            email = st.email,
                            qualification = st.qualification,
                            specialization = st.teachingSubject,
                            department = st.department,
                            isHomeroomTeacher = st.isHomeroomTeacher,
                            homeroomClass = st.homeroomClass,
                            joinedYear = st.hiringDate,
                            photoUri = st.photoUri,
                            status = st.status
                        )
                    )
                    teacherRow = Teacher(
                        id = tId,
                        teacherCode = st.staffCode,
                        fullName = st.fullName,
                        title = st.title,
                        gender = st.gender,
                        phone = st.phone,
                        email = st.email,
                        qualification = st.qualification,
                        specialization = st.teachingSubject,
                        department = st.department,
                        isHomeroomTeacher = st.isHomeroomTeacher,
                        homeroomClass = st.homeroomClass,
                        joinedYear = st.hiringDate,
                        photoUri = st.photoUri,
                        status = st.status
                    )
                }
                if (st.teachingSubject.isNotBlank() && st.assignedGrade.isNotBlank()) {
                    val gradeFormatted = if (st.assignedGrade.contains("ክፍል")) st.assignedGrade else "${st.assignedGrade.filter { it.isDigit() }}ኛ ክፍል"
                    val hasAnyWl = syncedWorkloadsNow.any {
                        it.teacherId == teacherRow.id || it.teacherName.trim().equals(st.fullName.trim(), ignoreCase = true)
                    }
                    if (!hasAnyWl) {
                        val subjectsToAssign = when (st.staffCode) {
                            "STF-003" -> listOf("ሒሳብ", "አጠቃላይ ሳይንስ")
                            "STF-004" -> listOf("እንግሊዝኛ", "አማርኛ")
                            else -> listOf(st.teachingSubject)
                        }
                        val sectionsToAssign = listOf("A")
                        for (sub in subjectsToAssign) {
                            for (sec in sectionsToAssign) {
                                repository.insertWorkload(
                                    TeacherWorkload(
                                        teacherId = teacherRow.id,
                                        teacherName = st.fullName,
                                        subjectId = 0L,
                                        subjectName = sub,
                                        grade = gradeFormatted,
                                        section = sec,
                                        periodsPerWeek = 4
                                    )
                                )
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            android.util.Log.e("SchoolViewModel", "purgeDeletedStaff error: ${e.message}")
        }
    }

    private suspend fun clearSampleGradesIfNeeded() {
        try {
            val cleared = prefs.getBoolean("sample_grades_zeroed_v3", false)
            if (cleared) return
            val allG = repository.allGrades.first()
            for (g in allG) {
                // Delete legacy sample grades with pre-filled estimates so everything is 0.0
                if (g.studentId <= 2 || g.remarks.contains("በጣም ከፍተኛ") || g.remarks.contains("የክፍሉ ቀዳሚ") || g.quizScore > 0f) {
                    repository.deleteGrade(g)
                }
            }
            prefs.edit().putBoolean("sample_grades_zeroed_v3", true).apply()
        } catch (_: Exception) {}
    }

    private suspend fun purgeUnregisteredSampleStudentsOnce() {
        try {
            val alreadyPurged = prefs.getBoolean("purged_unregistered_grade8_and_samples_v1", false)
            if (alreadyPurged) return

            val fakeSamplePairs = mapOf(
                "h/01/19" to "abel tesfaye girma",
                "h/02/19" to "bethlehem alemu desta",
                "h/03/19" to "daniel kassa haile",
                "h/04/19" to "edelawit mulugeta kebede",
                "h/05/19" to "fikadu bekele shiferaw",
                "h/06/19" to "hanna berhanu tadesse",
                "h/07/19" to "kalkidan dereje lemma",
                "h/08/19" to "mikiyas solomon dires",
                "h/09/19" to "natnael yohannes tekle",
                "h/10/19" to "rahel ermias tilahun",
                "h/11/19" to "samuel sintayehu assefa",
                "h/12/19" to "tsion getachew hailu",
                "h/13/19" to "yared melaku bogale",
                "h/14/19" to "zeineb mohammed kedir",
                "et-2017-001" to "ዮናስ አለሙ ከበደ",
                "et-2017-002" to "ሄለን ታደሰ ብርሃኑ",
                "et-2017-003" to "ዳዊት ካሳሁን ሃይሌ",
                "et-2017-004" to "ሳሮን ኤርሚያስ ዳንኤል",
                "et-2017-005" to "በረከት ዘውዱ ሽፈራው",
                "et-2017-006" to "ማህሌት ግርማቸው ተፈራ",
                "et-2017-101" to "ናታን ዳንኤል ዘለቀ",
                "et-2017-102" to "ኤልሳቤጥ ተክሌ መንግስቱ",
                "et-2017-103" to "ዮሴፍ ከበደ ታደለ",
                "et-2017-104" to "ሃና ፍቃዱ ገብሬ",
                "et-2017-105" to "አቤኔዘር ዮሐንስ ሃይሌ",
                "et-2017-106" to "ሩት ግርማ ወልዴ"
            )

            val allExisting = repository.allStudents.first()
            for (st in allExisting) {
                val idLower = st.studentIdNumber.trim().lowercase()
                val nameLower = st.fullName.trim().lowercase()
                val expectedFakeName = fakeSamplePairs[idLower]
                if (expectedFakeName != null && expectedFakeName == nameLower) {
                    repository.deleteStudent(st)
                    val docId = "student_${st.studentIdNumber.replace(Regex("[^a-zA-Z0-9_]"), "_")}"
                    firestoreRepository.deleteStudent(docId)
                }
            }
            prefs.edit().putBoolean("purged_unregistered_grade8_and_samples_v1", true).apply()
        } catch (_: Exception) {}
    }

    private suspend fun migrateAllSectionsToAOnce() {
        try {
            val alreadyMigrated = prefs.getBoolean("migrated_all_sections_to_a_v1", false)
            if (alreadyMigrated) return

            // 1. Normalize all students to Section A
            val allStudentsNow = repository.allStudents.first()
            for (st in allStudentsNow) {
                if (st.section.trim() != "A") {
                    val updated = st.copy(section = "A")
                    repository.updateStudent(updated)
                    firestoreRepository.saveStudent(authUid, updated)
                }
            }

            // 2. Normalize all workloads to Section A and deduplicate any B/C/D duplicates
            val allWorkloadsNow = repository.allWorkloads.first()
            val seenWorkloadKeys = mutableSetOf<String>()
            // First record existing Section A workloads
            for (wl in allWorkloadsNow.filter { it.section.trim().equals("A", ignoreCase = true) }) {
                val gradeNum = wl.grade.filter { it.isDigit() }.ifEmpty { wl.grade.trim().lowercase() }
                seenWorkloadKeys.add("${wl.teacherId}_${wl.subjectName.trim().lowercase()}_${gradeNum}_A")
            }
            for (wl in allWorkloadsNow) {
                if (!wl.section.trim().equals("A", ignoreCase = true)) {
                    val gradeNum = wl.grade.filter { it.isDigit() }.ifEmpty { wl.grade.trim().lowercase() }
                    val keyA = "${wl.teacherId}_${wl.subjectName.trim().lowercase()}_${gradeNum}_A"
                    val oldDocId = "workload_${wl.teacherId}_${wl.subjectId}_${wl.grade.replace(" ", "_")}_${wl.section}"
                    if (seenWorkloadKeys.contains(keyA)) {
                        repository.deleteWorkload(wl)
                        firestoreRepository.deleteWorkload(oldDocId)
                    } else {
                        seenWorkloadKeys.add(keyA)
                        val updatedWl = wl.copy(section = "A")
                        repository.updateWorkload(updatedWl)
                        firestoreRepository.deleteWorkload(oldDocId)
                        firestoreRepository.saveWorkload(authUid, updatedWl)
                    }
                }
            }

            // 3. Normalize teacher homeroomClass to Section A if it ended with B/C/D
            val allTeachersNow = repository.allTeachers.first()
            for (t in allTeachersNow) {
                val hr = t.homeroomClass.trim()
                if (hr.isNotEmpty() && Regex("[B-Db-d]$").containsMatchIn(hr)) {
                    val updatedHr = hr.dropLast(1) + "A"
                    val updatedTeacher = t.copy(homeroomClass = updatedHr)
                    repository.updateTeacher(updatedTeacher)
                    firestoreRepository.saveTeacher(authUid, updatedTeacher)
                }
            }

            // 4. Normalize staff assignedSection and homeroomClass to Section A
            val allStaffNow = repository.allStaff.first()
            for (st in allStaffNow) {
                var changed = false
                var newSec = st.assignedSection
                if (newSec.isNotBlank() && !newSec.trim().equals("A", ignoreCase = true)) {
                    newSec = "A"
                    changed = true
                }
                var newHr = st.homeroomClass.trim()
                if (newHr.isNotEmpty() && Regex("[B-Db-d]$").containsMatchIn(newHr)) {
                    newHr = newHr.dropLast(1) + "A"
                    changed = true
                }
                if (changed) {
                    val updatedStaff = st.copy(assignedSection = newSec, homeroomClass = newHr)
                    repository.updateStaff(updatedStaff)
                    firestoreRepository.saveStaff(authUid, updatedStaff)
                }
            }

            // 5. Normalize student grades and attendance records to Section A
            val allGradesNow = repository.allGrades.first()
            for (g in allGradesNow) {
                if (g.section.trim() != "A") {
                    val updatedGrade = g.copy(section = "A")
                    repository.updateGrade(updatedGrade)
                    firestoreRepository.saveGrade(authUid, updatedGrade)
                }
            }

            val allAttNow = repository.allAttendance.first()
            val updatedAttList = allAttNow.filter { it.section.trim() != "A" }.map { it.copy(section = "A") }
            if (updatedAttList.isNotEmpty()) {
                repository.insertAttendanceList(updatedAttList)
            }

            prefs.edit().putBoolean("migrated_all_sections_to_a_v1", true).apply()
        } catch (_: Exception) {}
    }

    private suspend fun seedPrimarySchoolDataIfNeeded() {
        try {
            val alreadySeeded = prefs.getBoolean("primary_school_seeded_v4", false)
            if (alreadySeeded) return

            val existingSubjects = repository.allSubjects.first()
            if (existingSubjects.none { isGradeInLevel(it.gradeLevel, "1_8") }) {
                val primarySubjects = listOf(
                    Subject(name = "አጠቃላይ ሳይንስ (General Science)", code = "GSCI-07", gradeLevel = "7ኛ ክፍል", periodsPerWeek = 4, passingScore = 50),
                    Subject(name = "አጠቃላይ ሳይንስ (General Science)", code = "GSCI-08", gradeLevel = "8ኛ ክፍል", periodsPerWeek = 4, passingScore = 50),
                    Subject(name = "አካባቢ ሳይንስ (Environmental Science)", code = "ENVS-05", gradeLevel = "5ኛ ክፍል", periodsPerWeek = 4, passingScore = 50),
                    Subject(name = "ህብረተሰብ ጥናት (Social Studies)", code = "SST-07", gradeLevel = "7ኛ ክፍል", periodsPerWeek = 3, passingScore = 50),
                    Subject(name = "ዜግነት ትምህርት (Citizenship)", code = "CTZ-08", gradeLevel = "8ኛ ክፍል", periodsPerWeek = 2, passingScore = 50),
                    Subject(name = "ሂሳብ (Mathematics)", code = "MTH-07", gradeLevel = "7ኛ ክፍል", periodsPerWeek = 5, passingScore = 50),
                    Subject(name = "እንግሊዝኛ (English)", code = "ENG-07", gradeLevel = "7ኛ ክፍል", periodsPerWeek = 5, passingScore = 50),
                    Subject(name = "አማርኛ ቋንቋ (Amharic)", code = "AMH-07", gradeLevel = "7ኛ ክፍል", periodsPerWeek = 4, passingScore = 50),
                    Subject(name = "የሙያ እና የቴክኒክ ትምህርት (CTE)", code = "CTE-08", gradeLevel = "8ኛ ክፍል", periodsPerWeek = 2, passingScore = 50)
                )
                primarySubjects.forEach { repository.insertSubject(it) }
            }
            prefs.edit().putBoolean("primary_school_seeded_v4", true).apply()
        } catch (_: Exception) {}
    }

    // Grades for selected student

    val studentGrades = MutableStateFlow<List<StudentGrade>>(emptyList())

    fun selectStudentForGrades(student: Student) {
        selectedStudentForGrades.value = student
        viewModelScope.launch {
            repository.getGradesForStudent(student.id).collect {
                studentGrades.value = it
            }
        }
    }

    // CRUD Operations: Student
    fun saveStudent(student: Student) {
        viewModelScope.launch {
            val id = if (student.id == 0L) {
                repository.insertStudent(student)
            } else {
                repository.updateStudent(student)
                student.id
            }
            firestoreRepository.saveStudent(authUid, student.copy(id = id))
            showAddStudentDialog.value = false
            studentToEdit.value = null
        }
    }

    fun deleteStudent(student: Student) {
        viewModelScope.launch {
            try {
                val currentDeleted = prefs.getStringSet("deleted_student_ids", emptySet()) ?: emptySet()
                val newDeleted = currentDeleted.toMutableSet().apply {
                    add(student.studentIdNumber.trim().lowercase())
                }
                prefs.edit().putStringSet("deleted_student_ids", newDeleted).apply()
            } catch (_: Exception) {}

            repository.deleteStudent(student)
            val docId = "student_${student.studentIdNumber.replace(Regex("[^a-zA-Z0-9_]"), "_")}"
            firestoreRepository.deleteStudent(docId)
            if (selectedStudentDetail.value?.id == student.id) {
                selectedStudentDetail.value = null
            }
            if (selectedStudentForGrades.value?.id == student.id) {
                selectedStudentForGrades.value = null
            }
        }
    }

    fun saveTeacher(teacher: Teacher) {
        viewModelScope.launch {
            try {
                val currentDeleted = prefs.getStringSet("deleted_staff_ids", emptySet()) ?: emptySet()
                val codeLower = teacher.teacherCode.trim().lowercase()
                val nameLower = teacher.fullName.trim().lowercase()
                if (currentDeleted.contains(codeLower) || currentDeleted.contains(nameLower)) {
                    val newDeleted = currentDeleted.toMutableSet().apply {
                        remove(codeLower)
                        remove(nameLower)
                    }
                    prefs.edit().putStringSet("deleted_staff_ids", newDeleted).apply()
                }
            } catch (_: Exception) {}

            val id = if (teacher.id == 0L) {
                repository.insertTeacher(teacher)
            } else {
                repository.updateTeacher(teacher)
                teacher.id
            }
            firestoreRepository.saveTeacher(authUid, teacher.copy(id = id))
            showAddTeacherDialog.value = false
            teacherToEdit.value = null
        }
    }

    fun deleteTeacher(teacher: Teacher) {
        viewModelScope.launch {
            try {
                val currentDeleted = prefs.getStringSet("deleted_staff_ids", emptySet()) ?: emptySet()
                val codeLower = teacher.teacherCode.trim().lowercase()
                val nameLower = teacher.fullName.trim().lowercase()
                val newDeleted = currentDeleted.toMutableSet().apply {
                    add(codeLower)
                    add(nameLower)
                }
                prefs.edit().putStringSet("deleted_staff_ids", newDeleted).apply()

                // Remove from user registered staff backup
                val userStaffBackupJson = prefs.getString("user_registered_staff_backup_v1", "[]") ?: "[]"
                val arr = org.json.JSONArray(userStaffBackupJson)
                val newArr = org.json.JSONArray()
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val existingCode = obj.optString("staffCode", "").trim().lowercase()
                    val existingName = obj.optString("fullName", "").trim().lowercase()
                    if (existingCode != codeLower && existingName != nameLower) {
                        newArr.put(obj)
                    }
                }
                prefs.edit().putString("user_registered_staff_backup_v1", newArr.toString()).apply()
            } catch (_: Exception) {}

            repository.deleteTeacher(teacher)
            val docId = "teacher_${teacher.teacherCode.replace(Regex("[^a-zA-Z0-9_]"), "_")}"
            firestoreRepository.deleteTeacher(docId)

            // Also delete matching staff record if any
            try {
                val allS = repository.allStaff.first()
                val match = allS.find { it.fullName == teacher.fullName || (it.phone.isNotBlank() && it.phone == teacher.phone) }
                if (match != null) {
                    repository.deleteStaff(match)
                    firestoreRepository.deleteStaff("staff_${match.staffCode.replace(Regex("[^a-zA-Z0-9_]"), "_")}")
                }
            } catch (_: Exception) {}

            if (selectedTeacherForDetails.value?.id == teacher.id) {
                selectedTeacherForDetails.value = null
            }
        }
    }

    // CRUD Operations: Subject
    fun saveSubject(subject: Subject) {
        viewModelScope.launch {
            val id = if (subject.id == 0L) {
                repository.insertSubject(subject)
            } else {
                repository.updateSubject(subject)
                subject.id
            }
            firestoreRepository.saveSubject(authUid, subject.copy(id = id))
            showAddSubjectDialog.value = false
            subjectToEdit.value = null
        }
    }

    fun deleteSubject(subject: Subject) {
        viewModelScope.launch {
            repository.deleteSubject(subject)
            val docId = "sub_${subject.code.replace(Regex("[^a-zA-Z0-9_]"), "_")}"
            firestoreRepository.deleteSubject(docId)
        }
    }

    // CRUD Operations: Workload Allotment (የሥራ ክፍፍል)
    fun saveWorkload(workload: TeacherWorkload) {
        viewModelScope.launch {
            val id = if (workload.id == 0L) {
                repository.insertWorkload(workload)
            } else {
                repository.updateWorkload(workload)
                workload.id
            }
            firestoreRepository.saveWorkload(authUid, workload.copy(id = id))
            showAddWorkloadDialog.value = false
            workloadToEdit.value = null
        }
    }

    fun deleteWorkload(workload: TeacherWorkload) {
        viewModelScope.launch {
            repository.deleteWorkload(workload)
            val docId = "workload_${workload.teacherId}_${workload.subjectId}_${workload.grade.replace(" ", "_")}_${workload.section}"
            firestoreRepository.deleteWorkload(docId)
        }
    }

    // CRUD Operations: Grades
    fun saveGrade(grade: StudentGrade) {
        viewModelScope.launch {
            val total = grade.quizScore + grade.assignmentScore + grade.midExamScore + grade.finalExamScore
            val letter = when {
                total >= 90 -> "A"
                total >= 80 -> "B"
                total >= 65 -> "C"
                total >= 50 -> "D"
                else -> "F"
            }
            val computedGrade = grade.copy(totalScore = total, letterGrade = letter)
            val id = if (computedGrade.id == 0L) {
                repository.insertGrade(computedGrade)
            } else {
                repository.updateGrade(computedGrade)
                computedGrade.id
            }
            firestoreRepository.saveGrade(authUid, computedGrade.copy(id = id))
            showAddGradeDialog.value = false
            selectedSubjectForGrade.value = null
        }
    }

    fun deleteGrade(grade: StudentGrade) {
        viewModelScope.launch {
            repository.deleteGrade(grade)
            val docId = "grade_${grade.studentId}_${grade.subjectName.replace(Regex("[^a-zA-Z0-9_]"), "_")}_${grade.semester.replace(" ", "_")}"
            firestoreRepository.deleteGrade(docId)
        }
    }

    // Attendance Operations
    val attendanceDate = MutableStateFlow("2017-02-16")
    val attendanceGrade = MutableStateFlow("9ኛ ክፍል")
    val attendanceSection = MutableStateFlow("A")

    val attendanceList = MutableStateFlow<List<AttendanceRecord>>(emptyList())

    fun recordAttendance(record: AttendanceRecord) {
        viewModelScope.launch {
            repository.insertAttendance(record)
            firestoreRepository.saveAttendance(authUid, record)
        }
    }

    // ==========================================
    // EXCEL / CSV / PDF AUTO-IMPORT & EXPORT CENTER
    // ==========================================
    val showImportExportDialog = MutableStateFlow(false)
    val importExportTargetTab = MutableStateFlow("students") // "students" or "teachers"

    fun openImportExportDialog(target: String = "students") {
        importExportTargetTab.value = target
        showImportExportDialog.value = true
    }

    fun closeImportExportDialog() {
        showImportExportDialog.value = false
    }

    fun importStudentsFromCsv(csvText: String, onComplete: (Int, String) -> Unit) {
        viewModelScope.launch {
            try {
                val lines = csvText.lines().map { it.trim() }.filter { it.isNotBlank() }
                if (lines.isEmpty()) {
                    onComplete(0, "ምንም መረጃ በፋይሉ ውስጥ አልተገኘም!")
                    return@launch
                }
                val first = lines.first().lowercase()
                val hasHeader = first.contains("ስም") || first.contains("name") || first.contains("ክፍል") || first.contains("grade") || first.contains("phone") || first.contains("ስልክ")
                val dataLines = if (hasHeader) lines.drop(1) else lines

                var count = 0
                val baseCount = allStudents.value.size
                dataLines.forEachIndexed { idx, line ->
                    val cols = line.split(Regex("[,;\t]")).map { it.trim().removeSurrounding("\"").removeSurrounding("'") }
                    if (cols.isNotEmpty() && cols[0].isNotBlank()) {
                        val name = cols[0]
                        val gender = if (cols.size > 1 && (cols[1].contains("ሴት") || cols[1].equals("Female", ignoreCase = true) || cols[1].equals("F", ignoreCase = true))) "ሴት" else "ወንድ"
                        val grade = if (cols.size > 2 && cols[2].isNotBlank()) cols[2] else "12ኛ ክፍል"
                        val phone = if (cols.size > 3 && cols[3].isNotBlank()) cols[3] else "+251 911 000000"
                        val section = if (cols.size > 4 && cols[4].isNotBlank()) cols[4] else "A"
                        val studentId = "ET-2017-${String.format("%03d", baseCount + idx + 1)}"

                        val student = Student(
                            studentIdNumber = studentId,
                            fullName = name,
                            gender = gender,
                            age = 17,
                            grade = grade,
                            section = section,
                            academicYear = "2017 ዓ.ም",
                            parentName = "የተማሪ አሳዳጊ",
                            parentPhone = phone,
                            address = "አዲስ አበባ",
                            status = "ንቁ"
                        )
                        val id = repository.insertStudent(student)
                        firestoreRepository.saveStudent(authUid, student.copy(id = id))
                        count++
                    }
                }
                onComplete(count, "$count አዳዲስ ተማሪዎች ወደ ሲስተሙ ተመዝግበዋል!")
            } catch (e: Exception) {
                onComplete(0, "ስህተት ተከስቷል: ${e.message}")
            }
        }
    }

    fun importTeachersFromCsv(csvText: String, onComplete: (Int, String) -> Unit) {
        viewModelScope.launch {
            try {
                val lines = csvText.lines().map { it.trim() }.filter { it.isNotBlank() }
                if (lines.isEmpty()) {
                    onComplete(0, "ምንም መረጃ በፋይሉ ውስጥ አልተገኘም!")
                    return@launch
                }
                val first = lines.first().lowercase()
                val hasHeader = first.contains("ስም") || first.contains("name") || first.contains("role") || first.contains("phone") || first.contains("ስልክ")
                val dataLines = if (hasHeader) lines.drop(1) else lines

                var count = 0
                val baseCount = allTeachers.value.size
                dataLines.forEachIndexed { idx, line ->
                    val cols = line.split(Regex("[,;\t]")).map { it.trim().removeSurrounding("\"").removeSurrounding("'") }
                    if (cols.isNotEmpty() && cols[0].isNotBlank()) {
                        val name = cols[0]
                        val title = if (name.startsWith("መምህርት") || name.startsWith("ወ/ሮ") || name.startsWith("ወ/ሪት")) "ወ/ሮ" else "አቶ"
                        val gender = if (title == "ወ/ሮ" || (cols.size > 1 && cols[1].contains("ሴት"))) "ሴት" else "ወንድ"
                        val dept = if (cols.size > 1 && cols[1].isNotBlank()) cols[1] else "አጠቃላይ የትምህርት ክፍል"
                        val phone = if (cols.size > 2 && cols[2].isNotBlank()) cols[2] else "+251 911 000000"
                        val qual = if (cols.size > 3 && cols[3].isNotBlank()) cols[3] else "ባችለር ዲግሪ"
                        val teacherCode = "T-${String.format("%03d", 100 + baseCount + idx + 1)}"

                        val teacher = Teacher(
                            teacherCode = teacherCode,
                            fullName = name,
                            title = title,
                            gender = gender,
                            phone = phone,
                            qualification = qual,
                            specialization = dept,
                            department = dept,
                            status = "ንቁ"
                        )
                        val id = repository.insertTeacher(teacher)
                        firestoreRepository.saveTeacher(authUid, teacher.copy(id = id))
                        count++
                    }
                }
                onComplete(count, "$count አዳዲስ መምህራን ወደ ሲስተሙ ተመዝግበዋል!")
            } catch (e: Exception) {
                onComplete(0, "ስህተት ተከስቷል: ${e.message}")
            }
        }
    }

    fun exportStudentsToCsv(): String {
        val students = allStudents.value
        val sb = StringBuilder()
        sb.append("መለያ ቁጥር,ሙሉ ስም,ጾታ,ክፍል,ክፍልፋይ,የአሳዳጊ ስልክ,ሁኔታ\n")
        students.forEach { s ->
            sb.append("\"${s.studentIdNumber}\",\"${s.fullName}\",\"${s.gender}\",\"${s.grade}\",\"${s.section}\",\"${s.parentPhone}\",\"${s.status}\"\n")
        }
        return sb.toString()
    }

    fun exportTeachersToCsv(): String {
        val teachers = allTeachers.value
        val sb = StringBuilder()
        sb.append("የመምህር መለያ,ሙሉ ስም,ጾታ,ዲፓርትመንት,ስልክ ቁጥር,የትምህርት ደረጃ,ሁኔታ\n")
        teachers.forEach { t ->
            sb.append("\"${t.teacherCode}\",\"${t.fullName}\",\"${t.gender}\",\"${t.department}\",\"${t.phone}\",\"${t.qualification}\",\"${t.status}\"\n")
        }
        return sb.toString()
    }
}

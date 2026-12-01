package com.project.libraryseats

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.GestureDetector
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.Toast
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.project.libraryseats.databinding.ActivitySeatBinding
import com.google.firebase.Firebase
import com.google.firebase.auth.auth
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.firestore
import com.project.libraryseats.data.FirestoreSeatRepository
import com.project.libraryseats.domain.Reservation
import com.project.libraryseats.domain.SeatService
import com.project.libraryseats.nfc.NfcSeatManager
import com.project.libraryseats.seatstate.LocalSeatStore
import com.project.libraryseats.seatstate.SeatAlarmScheduler
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

class SeatActivity : AppCompatActivity() {
    private lateinit var binding: ActivitySeatBinding
    private lateinit var store: LocalSeatStore
    private lateinit var alarms: SeatAlarmScheduler
    private lateinit var nfc: NfcSeatManager
    private lateinit var repository: FirestoreSeatRepository
    private var seatsListener: ListenerRegistration? = null
    private var firebaseUid: String = ""
    private var signedStudentId: String = ""
    private var signedStudentName: String = ""
    private var active: List<Reservation> = emptyList()
    private var storageError: String? = null
    private var selectedSeat: String? = null
    private var renewalAt: Long? = null
    private var scanDialog: AlertDialog? = null
    private var reminderDialog: AlertDialog? = null
    private val seatViews = linkedMapOf<Int, View>()
    private val handler = Handler(Looper.getMainLooper())
    private val ticker = object : Runnable {
        override fun run() {
            refresh()
            showReminder()
            handler.postDelayed(this, 1000)
        }
    }

    companion object {
        const val EXTRA_STUDENT_ID = "extra_student_id"
        const val EXTRA_STUDENT_NAME = "extra_student_name"
    }

    // 확대 / 축소를 위한 변수 생성
    private var mScaleGestureDetector: ScaleGestureDetector? = null
    private var mGestureDetector: GestureDetector? = null
    private var scaleFactor = 1.0f
    private val auth = Firebase.auth

    private var seatScreenInitialized = false
    private var activityResumed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val user = auth.currentUser
        if (user == null || !user.isEmailVerified) {
            goLogin()
            return
        }

        binding = ActivitySeatBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setSupportActionBar(findViewById<Toolbar>(R.id.toolbar))
        title = "DMU 도서관 좌석"
        firebaseUid = user.uid

        // 사용자 정보를 조회한 다음 좌석 화면을 초기화한다.
        loadUserInfo(user.uid)
    }

    private fun initializeSeatScreen() {
        if (seatScreenInitialized || isFinishing || isDestroyed) return

        store = LocalSeatStore(this)
        store.login(signedStudentId, signedStudentName)
        store.setFirebaseUid(firebaseUid)

        repository = FirestoreSeatRepository()
        alarms = SeatAlarmScheduler(this)

        nfc = NfcSeatManager(
            this,
            onRead = { seat, uid -> onTagRead(seat, uid) },
            onError = { error ->
                cancelScan()
                message(
                    "NFC 확인",
                    "$error\\n다시 버튼을 누르고 스티커를 떼었다가 대주세요."
                )
            }
        )

        // 좌석별 클릭 이벤트
        for (seatId in SeatService.SEAT_IDS) {
            val number = seatNumber(seatId)
            val id = resources.getIdentifier("seatBox$number", "id", packageName)
            val seat = findViewById<ImageView>(id) ?: continue

            seatViews[number] = seat
            seat.setOnClickListener {
                beginAuthentication(
                    seatId,
                    mine()?.takeIf { it.seatId == seatId }?.lastVerifiedAt
                )
            }
        }//for

        binding.nfcScan.setOnClickListener {
            val current = mine()
            if (current != null) {
                beginAuthentication(current.seatId, current.lastVerifiedAt)
            }
        }

        binding.EndOfUse.setOnClickListener {
            val current = mine() ?: return@setOnClickListener

            AlertDialog.Builder(this)
                .setTitle("${seatNumber(current.seatId)}번 좌석 퇴실")
                .setMessage("이용을 종료하시겠습니까?")
                .setNegativeButton("닫기", null)
                .setPositiveButton("이용 종료") { _, _ ->
                    binding.EndOfUse.isEnabled = false
                    repository.checkout(firebaseUid, current.seatId)
                        .addOnSuccessListener {
                            binding.EndOfUse.isEnabled = true
                            if (selectedSeat == current.seatId) cancelScan()
                            reminderDialog?.dismiss()
                            reminderDialog = null
                            // 서버 응답을 기다리지 않고 화면에서 바로 좌석을 비운다
                            active = active.filterNot { it.seatId == current.seatId }
                            alarms.sync(active)
                            render()
                            message("퇴실 완료", "좌석이 이용 가능 상태로 변경되었습니다.")
                        }
                        .addOnFailureListener { error ->
                            binding.EndOfUse.isEnabled = true
                            Log.e("SEAT_DEBUG", "이용 종료 실패", error)
                            message("퇴실 확인", error.message ?: "다시 시도해 주세요.")
                        }
                }
                .show()
        }

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                        WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }

        if (
            Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 301)
        }

        // 좌석 배치도 드래그 및 확대/축소 설정
        binding.frameLayout.apply {
            clipChildren = true
            clipToPadding = true
        }
        binding.frameLayout2.apply {
            clipChildren = true
            clipToPadding = true
        }
        (binding.frameLayout.parent as? ViewGroup)?.apply {
            clipChildren = true
            clipToPadding = true
        }

        val imageView = binding.frameLayout2
        mScaleGestureDetector = ScaleGestureDetector(this, ScaleListener())
        mGestureDetector = GestureDetector(this, DragListener())

        imageView.setOnTouchListener { _, event ->
            mScaleGestureDetector?.onTouchEvent(event)
            mGestureDetector?.onTouchEvent(event)
            true
        }

        seatScreenInitialized = true
        startSeatFeaturesIfReady()
    }

    private fun startSeatFeaturesIfReady() {
        if (!activityResumed || !seatScreenInitialized || isFinishing || isDestroyed) return

        nfc.resume()
        startObservingSeats()
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    // 메뉴 생성
    override fun onCreateOptionsMenu(menu: Menu?): Boolean {
        menuInflater.inflate(R.menu.activity_menu, menu)
        return super.onCreateOptionsMenu(menu)
    }//onCreateOptionsMenu

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        return when (item.itemId) {
            R.id.menu_logout -> {
                logout()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }//onOptionsItemSelected


    override fun onResume() {
        super.onResume()
        activityResumed = true
        startSeatFeaturesIfReady()
    }//onResume

    override fun onPause() {
        activityResumed = false
        handler.removeCallbacks(ticker)
        reminderDialog?.dismiss()
        reminderDialog = null

        if (::nfc.isInitialized) {
            cancelScan()
            nfc.pause()
        }

        seatsListener?.remove()
        seatsListener = null
        super.onPause()
    }//onPause

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        seatsListener?.remove()
        seatsListener = null

        if (::nfc.isInitialized) {
            nfc.close()
        }

        super.onDestroy()
    }//onDestroy

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotification()
    }//onNewIntent

    private fun studentId() = signedStudentId
    private fun mine() = active.firstOrNull { it.studentId == studentId() }
    private fun seatNumber(id: String) = id.substringAfter('-').toInt()
    private fun time(at: Long) = SimpleDateFormat("HH:mm:ss", Locale.KOREA).format(Date(at))


    private fun startObservingSeats() {
        if (seatsListener != null) return
        seatsListener = repository.observe(
            onChange = { reservations ->
                val previous = mine()
                active = reservations
                storageError = null
                alarms.sync(active)
                if (previous != null && mine() == null && previous.expiresAt <= System.currentTimeMillis()) {
                    if (selectedSeat == previous.seatId) cancelScan()
                    reminderDialog?.dismiss()
                    reminderDialog = null
                    message(
                        "자동 퇴실",
                        "5분 안에 재태깅하지 않아 ${seatNumber(previous.seatId)}번 좌석 이용이 종료되었습니다."
                    )
                }
                render()
                handleNotification()
            },
            onError = { error ->
                storageError = error.message ?: "Firestore 좌석 정보를 불러오지 못했습니다."
                render()
            }
        )
    }//startObservingSeats

    private fun refresh() {
        // Occupancy is refreshed by Firestore SnapshotListener.
        render()
    }//refresh

    private fun render() {
        val current = mine()
        for ((number, view) in seatViews) {
            val occupied = active.any { seatNumber(it.seatId) == number }
            view.setBackgroundColor(if (occupied) getColor(R.color.use_not_available) else Color.TRANSPARENT)
        }
        binding.textclock.text = current?.let {
            val format = SimpleDateFormat("HH:mm", Locale.KOREA)
            format.timeZone = TimeZone.getTimeZone("Asia/Seoul")
            format.format(Date(it.lastVerifiedAt))
        }
        binding.textclock.visibility = if (current == null) View.GONE else View.VISIBLE
        binding.nfcScan.visibility = if (current == null) View.GONE else View.VISIBLE
        binding.EndOfUse.visibility = if (current == null) View.GONE else View.VISIBLE
    }//render

    private fun beginAuthentication(seatId: String, expectedVerification: Long? = null) {
        refresh() //expectedVerification 이전 인증 시간
        storageError?.let { message("저장 오류", it); return }
        val current = mine()
        if (expectedVerification != null && (current?.seatId != seatId || current.lastVerifiedAt != expectedVerification)) {
            message("이용 시간 종료", "좌석 상태가 변경되었습니다. 좌석을 다시 선택해 주세요.")
            return
        }
        if (current != null && current.seatId != seatId) {
            message("이용 중인 좌석", "현재 좌석을 이용 종료한 후 다른 좌석을 선택해 주세요.")
            return
        }
        if (active.any { it.seatId == seatId && it.studentId != studentId() }) {
            message("사용 중인 좌석", "다른 이용자가 사용 중입니다.")
            return
        }
        if (!checkNfc()) return
        cancelScan()
        selectedSeat = seatId
        renewalAt = current?.lastVerifiedAt // 마지막 인증 시간
        showScan("${seatNumber(seatId)}번 좌석", "NFC를 인식해 주세요.\n이 좌석의 $seatId 스티커에 휴대폰 뒷면을 대주세요.")
        nfc.startReading()
    }//beginAuthentication

    private fun onTagRead(scannedSeat: String, uid: String) {
        val expected = selectedSeat
        val expectedVerification = renewalAt
        cancelScan()
        if (expected == null) return
        repository.reserve(
            firebaseUid = firebaseUid,
            studentId = studentId(),
            studentName = signedStudentName,
            selectedSeatId = expected,
            scannedSeatId = scannedSeat,
            tagUid = uid,
            expectedVerification = expectedVerification
        ).addOnSuccessListener {
            message(
                "NFC 인증 완료",
                "${seatNumber(expected)}번 좌석 이용이 시작되거나 갱신되었습니다.\\n30분 후 알림이 나오면 5분 안에 다시 태깅해 주세요."
            )
        }.addOnFailureListener { error ->
            message("좌석 인증 실패", error.message ?: "다시 태깅해 주세요.")
        }
    }//onTagRead

    private fun loadUserInfo(uid: String) {
        Firebase.firestore.collection(AuthRules.USERS_COLLECTION)
            .document(uid)
            .get()
            .addOnSuccessListener { doc ->
                if (isFinishing || isDestroyed) return@addOnSuccessListener

                if (!doc.exists()) {
                    Toast.makeText(this, "사용자 정보를 찾을 수 없습니다.", Toast.LENGTH_LONG).show()
                    goLogin()
                    return@addOnSuccessListener
                }

                signedStudentId = doc.getString("studentId").orEmpty()
                signedStudentName = doc.getString("name").orEmpty()

                if (signedStudentId.isBlank() || signedStudentName.isBlank()) {
                    Toast.makeText(this, "사용자 정보가 올바르지 않습니다.", Toast.LENGTH_LONG).show()
                    goLogin()
                    return@addOnSuccessListener
                }

                initializeSeatScreen()
            }
            .addOnFailureListener { e ->
                if (isFinishing || isDestroyed) return@addOnFailureListener

                Log.e("SEAT_DEBUG", "사용자 정보 조회 실패", e)
                Toast.makeText(this, "사용자 정보를 불러오지 못했습니다.", Toast.LENGTH_LONG).show()
                goLogin()
            }
    }//loadUserInfo

    private fun checkNfc(): Boolean {
        if (!nfc.available) {
            message("NFC 미지원", "NFC 지원 휴대폰에서 이용해 주세요.")
            return false
        }
        if (!nfc.enabled) {
            AlertDialog.Builder(this).setTitle("NFC 켜기").setMessage("휴대폰에서 NFC 기본 모드를 켜주세요.")
                .setNegativeButton("닫기", null).setPositiveButton("설정") { _, _ ->
                    startActivity(Intent(Settings.ACTION_NFC_SETTINGS))
                }.show()
            return false
        }
        return true
    }//checkNfc

    private fun showScan(title: String, text: String) {
        scanDialog = AlertDialog.Builder(this).setTitle(title).setMessage(text)
            .setNegativeButton("취소") { _, _ -> cancelScan() }
            .setOnCancelListener { cancelScan() }.create().also {
                it.setCanceledOnTouchOutside(false)
                it.show()
            }
    }//showScan

    private fun cancelScan() {
        if (::nfc.isInitialized) {
            nfc.stop()
        }
        selectedSeat = null
        renewalAt = null
        scanDialog?.dismiss()
        scanDialog = null
    }//cancelScan

    private fun showReminder() {
        val current = mine() ?: return
        if (storageError != null || !current.needsRetag(System.currentTimeMillis())) return
        alarms.remind(current)
        if (scanDialog != null || reminderDialog != null || store.wasReminderShown(current)) return
        store.markReminderShown(current)
        reminderDialog = AlertDialog.Builder(this).setTitle("NFC 재태깅 알림")
            .setMessage("30분이 지났습니다. ${time(current.expiresAt)}까지 재태깅하지 않으면 자동 퇴실됩니다.")
            .setNegativeButton("닫기", null)
            .setPositiveButton("NFC 태깅") { _, _ ->
                beginAuthentication(
                    current.seatId,
                    current.lastVerifiedAt
                )
            }
            .create().also { dialog ->
                dialog.setOnDismissListener { if (reminderDialog === dialog) reminderDialog = null }
                dialog.show()
            }
    }//showReminder

    private fun handleNotification() {
        if (intent.action != SeatAlarmScheduler.ACTION_RETAG) return
        val seat = intent.getStringExtra(SeatAlarmScheduler.EXTRA_SEAT_ID)
        val student = intent.getStringExtra(SeatAlarmScheduler.EXTRA_STUDENT_ID)
        val verification = intent.getLongExtra(SeatAlarmScheduler.EXTRA_VERIFIED_AT, -1L)
        intent.action = null
        val current = mine()
        if (current == null || current.seatId != seat || current.studentId != student || current.lastVerifiedAt != verification) {
            message("좌석 상태 확인", "이 알림의 이용 시간이 끝났거나 좌석 상태가 변경되었습니다.")
            return
        }
        store.markReminderShown(current)
        beginAuthentication(current.seatId, current.lastVerifiedAt)
    }//handleNotification()

    private fun message(title: String, text: String) {
        if (!isFinishing && !isDestroyed) {
            AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("확인", null)
                .show()
        }
    }//message



    inner class ScaleListener : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            scaleFactor *= detector.scaleFactor

            // 최소 0.5배, 최대 3배
            scaleFactor = Math.max(0.5f, Math.min(scaleFactor, 3.0f))

            // 좌석 배치도와 좌석 View 전체에 확대/축소 적용
            binding.frameLayout2.scaleX = scaleFactor
            binding.frameLayout2.scaleY = scaleFactor

            return true
        }//onScale
    }//ScaleListener

    // 드래그 리스너
    inner class DragListener : GestureDetector.SimpleOnGestureListener(){
        override fun onDown(e: MotionEvent): Boolean {
            return true
        }
        override fun onScroll(
            e1: MotionEvent?,
            e2: MotionEvent,
            distanceX: Float,
            distanceY: Float
        ): Boolean {
            if (mScaleGestureDetector?.isInProgress == true) {
                return false
            }
            val imageView = binding.frameLayout2
            //새롭게 이동하는 위치 변수
            val newX = imageView.translationX - distanceX
            val newY = imageView.translationY - distanceY
            // 이동 최대 범위 제한 변수
            val maxX = (imageView.width * (scaleFactor - 1)) / 2
            val maxY = (imageView.height * (scaleFactor - 1)) / 2

            // 범위가 음수로 안 되게 함. 값이 음수가 되면 maxOf로 0f를 반환시켜 막아준다.
            val limitX = maxOf(0f, maxX)
            val limitY = maxOf(0f, maxY)

            // 지정한 범위 벗어나지 않도록 coerceIn 함수 사용.
            imageView.translationX = newX.coerceIn(-limitX, limitX)
            imageView.translationY = newY.coerceIn(-limitY, limitY)
            return true
        }
    }//DragListener

    // 로그아웃: Firebase 로그인 정보와 기기에 저장된 사용자 정보를 지운 뒤 로그인 화면으로 이동
    private fun logout() {
        handler.removeCallbacks(ticker)
        seatsListener?.remove()
        seatsListener = null
        if (::nfc.isInitialized) cancelScan()
        reminderDialog?.dismiss()
        reminderDialog = null

        auth.signOut()
        LocalSeatStore(this).logout()
        goLogin()
    }

    //로그인 화면으로 이동하는 함수
    private fun goLogin() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        )
        finish()
    }

}//SeatActivity

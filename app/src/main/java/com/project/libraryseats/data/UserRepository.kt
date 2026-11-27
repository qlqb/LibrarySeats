package com.project.libraryseats.data

import com.google.firebase.Firebase
import com.google.firebase.firestore.firestore
import com.project.libraryseats.AuthRules

data class UserInfo(
    val studentId: String,
    val studentName: String
)

class UserRepository {

    private val db = Firebase.firestore

    fun getUserInfo(
        uid: String,
        onSuccess: (UserInfo) -> Unit,
        onFailure: (Exception) -> Unit
    ) {
        db.collection(AuthRules.USERS_COLLECTION)
            .document(uid)
            .get()
            .addOnSuccessListener { doc ->

                val studentId = doc.getString("studentId")
                val studentName = doc.getString("name")

                if (studentId.isNullOrBlank() ||
                    studentName.isNullOrBlank()
                ) {
                    onFailure(
                        Exception("학번 또는 이름이 없습니다.")
                    )
                    return@addOnSuccessListener
                }

                onSuccess(
                    UserInfo(
                        studentId = studentId,
                        studentName = studentName
                    )
                )
            }
            .addOnFailureListener { e ->
                onFailure(e)
            }
    }
}

/*
 * ************************************************************************
 *  RemoteAccessOTP.kt
 * *************************************************************************
 * Copyright © 2025 VLC authors and VideoLAN
 * Author: Nicolas POMEPUY
 * This program is free software; you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 2 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program; if not, write to the Free Software
 * Foundation, Inc., 51 Franklin Street, Fifth Floor, Boston MA 02110-1301, USA.
 * **************************************************************************
 *
 *
 */

package org.videolan.vlc.remoteaccessserver

import android.content.Context
import androidx.core.app.NotificationManagerCompat
import org.videolan.resources.NotificationIds
import org.videolan.vlc.gui.helpers.NotificationHelper
import org.videolan.vlc.remoteaccessserver.ssl.SecretGenerator
import org.videolan.vlc.remoteaccessserver.utils.CypherUtils
import org.videolan.vlc.util.RemoteAccessUtils
import java.security.MessageDigest
import java.security.SecureRandom


object RemoteAccessOTP {

    /**
     * How many wrong codes are accepted while codes are waiting, from all the addresses together. Then the codes that
     * wait are dropped and a new one has to be asked for: a code can be guessed only a few times, whatever the speed of
     * the attacker. (The speed itself is limited by [OtpThrottle].)
     */
    private const val MAX_WRONG_CODES = 10

    // every use of the list is inside synchronized(codes): the requests are served by several threads at once
    private val codes = ArrayList<OTPCode>()
    private val secureRandom = SecureRandom()
    private var wrongCodes = 0

    /**
     * generate an [OTPCode] and store it in memory for later use
     *
     * @return the generate [OTPCode]
     */
    private fun generateOTPCode(): OTPCode {
        val code = generateCode()
        val otpCode = OTPCode(code, SecretGenerator.generateRandomString(), System.currentTimeMillis() + 60000)
        synchronized(codes) {
            codes.add(otpCode)
            wrongCodes = 0
        }
        return otpCode
    }

    fun generateCode(): String = (secureRandom.nextInt(900000) + 100000).toString()

    /**
     * Verify if the code is valid by using the challenge. The hashes are compared in constant time, and after
     * [MAX_WRONG_CODES] wrong codes the codes that wait are dropped.
     *
     * @param appContext the app context used to cancel the notification
     * @param saltedCode the sha256 of the code + challenge to verify
     * @return true if the code is valid
     */
    fun verifyCode(appContext: Context, saltedCode: String): Boolean {
        val given = saltedCode.toByteArray(Charsets.UTF_8)
        val result = synchronized(codes) {
            val now = System.currentTimeMillis()
            val match = codes.firstOrNull {
                now < it.expiration && MessageDigest.isEqual(CypherUtils.hash(it.code + it.challenge).toByteArray(Charsets.UTF_8), given)
            }
            if (match != null) {
                codes.remove(match)
                wrongCodes = 0
                CodeResult.VALID
            } else if (codes.isEmpty()) {
                CodeResult.WRONG
            } else {
                wrongCodes++
                if (wrongCodes >= MAX_WRONG_CODES) {
                    codes.clear()
                    wrongCodes = 0
                    CodeResult.DROPPED
                } else {
                    CodeResult.WRONG
                }
            }
        }
        if (result != CodeResult.WRONG) {
            with(NotificationManagerCompat.from(appContext)) {
                cancel(NotificationIds.REMOTE_ACCESS_OTP.id)
            }
        }
        return result == CodeResult.VALID
    }

    /** What [verifyCode] found: the code is right, wrong, or wrong and it was the last guess that is allowed (the codes that waited are gone) */
    private enum class CodeResult { VALID, WRONG, DROPPED }

    /**
     * Get the first code that is still valid
     *
     * @param appContext the app context used to manage the notification
     * @return the first valid code or a new one if none is found
     */
    fun getFirstValidCode(appContext: Context): OTPCode {
        val valid: OTPCode? = synchronized(codes) {
            val now = System.currentTimeMillis()
            codes.removeAll { now >= it.expiration }
            codes.firstOrNull()
        }
        if (valid != null) return valid
        val code = generateOTPCode()
        val notification = NotificationHelper.createRemoteAccessOtpNotification(appContext, code.code)
        with(NotificationManagerCompat.from(appContext)) {
            notify(NotificationIds.REMOTE_ACCESS_OTP.id, notification)
        }
        return code
    }

    /**
     * Remove the code corresponding to the challenge
     *
     * @param challenge
     */
    fun removeCodeWithChallenge(challenge: String) {
        synchronized(codes) {
            codes.remove(codes.find { challenge == it.challenge })
        }
    }

    /**
     * Remove code when the "it's not me" button is pressed
     *
     * @param code the code to remove
     */
    fun removeCode(appContext: Context, code: String) {
        synchronized(codes) {
            codes.remove(codes.find { code == it.code })
        }
        with(NotificationManagerCompat.from(appContext)) {
            cancel(NotificationIds.REMOTE_ACCESS_OTP.id)
        }
    }

    suspend fun removeAllCodes(appContext: Context) {
        synchronized(codes) {
            codes.clear()
            wrongCodes = 0
        }
        with(NotificationManagerCompat.from(appContext)) {
            cancel(NotificationIds.REMOTE_ACCESS_OTP.id)
        }
        RemoteAccessUtils.otpFlow.emit(null)
    }
}

data class OTPCode(val code: String, val challenge: String, val expiration: Long)
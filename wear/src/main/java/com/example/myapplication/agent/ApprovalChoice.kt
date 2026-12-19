package com.example.myapplication.agent

/** Only the coroutine that receives an unexpired approval may persist its command. */
internal enum class ApprovalChoice { DENY, ALLOW_ONCE, ALLOW_AND_REMEMBER }

package app.basboost

import org.junit.Assert.*
import org.junit.Test

class OtaReplyTest {
    @Test fun boardAndTransportErrorsAreDistinct() {
        val error = assertThrows(IllegalStateException::class.java) { OtaReply(OtaOp.WRITE, 133).checked() }
        assertTrue(error.message!!.contains("133"))
        assertThrows(IllegalStateException::class.java) { OtaReply(OtaOp.READ, 0).checked() }
        for (code in 3..5) {
            val reply = OtaReply(OtaOp.READ, 0, code)
            val e = assertThrows(IllegalStateException::class.java) { checkOtaStatus(reply.checked(), 1) }
            assertTrue(e.message!!.contains("код $code"))
        }
    }

    @Test fun commitNeedsBoardConfirmation() {
        checkOtaStatus(1, 1)
        checkOtaStatus(2, 2)
        assertThrows(IllegalStateException::class.java) { checkOtaStatus(1, 2) }
    }
}

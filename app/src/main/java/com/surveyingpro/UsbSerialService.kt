package com.surveyingpro

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.IBinder
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import kotlin.concurrent.thread

/**
 * Keeps the USB serial connection alive while MainActivity is backgrounded.
 * The service owns the UsbSerialPort; the Activity receives data broadcasts
 * and continues using its existing GSI parser.
 */
class UsbSerialService : Service() {
    companion object {
        const val ACTION_START = "com.surveyingpro.usb.START"
        const val ACTION_WRITE_HEX = "com.surveyingpro.usb.WRITE_HEX"
        const val EXTRA_WRITE_HEX = "usb_write_hex"
        const val ACTION_DATA = "com.surveyingpro.usb.DATA"
        const val ACTION_STATE = "com.surveyingpro.usb.STATE"
        const val EXTRA_DEVICE = "usb_device"
        const val EXTRA_DATA = "usb_data"
        const val EXTRA_MESSAGE = "usb_message"
        private const val CHANNEL_ID = "surveying_usb_connection"
        private const val NOTIFICATION_ID = 7301
    }

    private var serialPort: UsbSerialPort? = null
    private var reader: Thread? = null
    @Volatile private var running = false
    private val writeLock = Any()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_WRITE_HEX) {
            val hex = intent.getStringExtra(EXTRA_WRITE_HEX).orEmpty()
            writeHexCommand(hex)
            return START_STICKY
        }
        if (intent?.action != ACTION_START) return START_NOT_STICKY
        val device = if (Build.VERSION.SDK_INT >= 33) {
            intent.getParcelableExtra(EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(EXTRA_DEVICE) as? UsbDevice
        }
        if (device == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification("در حال اتصال به توتال‌استیشن…"))
        closeSerial()
        openSerial(device)
        return START_REDELIVER_INTENT
    }

    private fun openSerial(device: UsbDevice) {
        try {
            val manager = getSystemService(Context.USB_SERVICE) as UsbManager
            if (!manager.hasPermission(device)) {
                sendState("مجوز USB در دسترس نیست؛ دوباره اتصال را بزن.")
                stopSelf()
                return
            }
            val driver = UsbSerialProber.getDefaultProber()
                .findAllDrivers(manager)
                .firstOrNull { it.device.deviceId == device.deviceId }
                ?: throw IllegalStateException("درایور مبدل USB-Serial پیدا نشد.")

            val connection = manager.openDevice(device)
                ?: throw IllegalStateException("باز کردن دستگاه USB ناموفق بود.")
            val port = driver.ports.firstOrNull()
                ?: throw IllegalStateException("درگاه سریال در دسترس نیست.")
            try {
                port.open(connection)
                port.setParameters(9600, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            } catch (e: Exception) {
                try { port.close() } catch (_: Exception) {}
                try { connection.close() } catch (_: Exception) {}
                throw e
            }
            serialPort = port
            running = true
            sendState("اتصال پایدار برقرار است | 9600 / 8-N-1 | تا زمان قطع دستی فعال می‌ماند.")
            startReader(port)
        } catch (e: Exception) {
            sendState("اتصال USB ناموفق: ${e.message ?: e.javaClass.simpleName}")
            closeSerial()
            stopSelf()
        }
    }

    /**
     * Sends explicitly supplied hexadecimal bytes to the connected instrument.
     * No instrument command is hard-coded here: callers must only supply a
     * command verified for the exact instrument firmware/protocol.
     */
    private fun writeHexCommand(hex: String) {
        val port = serialPort
        if (!running || port == null) {
            sendState("فرمان ارسال نشد: اتصال سریال فعال نیست.")
            return
        }
        val compact = hex.replace(" ", "").replace("\\n", "").replace("\\r", "")
        if (compact.isEmpty() || compact.length % 2 != 0 ||
            compact.length > 256 || !compact.matches(Regex("[0-9A-Fa-f]+"))) {
            sendState("فرمان ارسال نشد: قالب HEX نامعتبر است.")
            return
        }
        try {
            val bytes = ByteArray(compact.length / 2) { index ->
                compact.substring(index * 2, index * 2 + 2).toInt(16).toByte()
            }
            synchronized(writeLock) {
                if (!running || serialPort !== port) {
                    throw IllegalStateException("اتصال سریال تغییر کرده است.")
                }
                port.write(bytes, 1000)
            }
            sendState("بایت‌های فرمان سریال ارسال شدند؛ پاسخ دستگاه باید جداگانه بررسی شود.")
        } catch (e: Exception) {
            sendState("ارسال فرمان سریال ناموفق: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun startReader(port: UsbSerialPort) {
        reader = thread(name = "SurveyingUsbReader", start = true) {
            val bytes = ByteArray(1024)
            while (running && !Thread.currentThread().isInterrupted) {
                try {
                    val count = port.read(bytes, 500)
                    if (count > 0) {
                        val chunk = String(bytes, 0, count, Charsets.ISO_8859_1)
                        sendBroadcast(Intent(ACTION_DATA).setPackage(packageName).putExtra(EXTRA_DATA, chunk))
                    }
                } catch (e: Exception) {
                    if (running) sendState("ارتباط USB قطع شد: ${e.message ?: "خطای خواندن"}")
                    running = false
                    break
                }
            }
            if (running) {
                running = false
                sendState("خواندن اطلاعات توتال‌استیشن متوقف شد.")
            }
        }
    }

    private fun sendState(message: String) {
        sendBroadcast(Intent(ACTION_STATE).setPackage(packageName).putExtra(EXTRA_MESSAGE, message))
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(message))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "ارتباط توتال‌استیشن",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "نمایش وضعیت اتصال USB توتال‌استیشن در پس‌زمینه"
                setShowBadge(false)
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                .createNotificationChannel(channel)
        }
    }

    private fun buildNotification(message: String): Notification {
        val openApp = PendingIntent.getActivity(
            this,
            7302,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)
        )
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle("Surveying Pro | اتصال توتال‌استیشن")
            .setContentText(message.take(110))
            .setStyle(Notification.BigTextStyle().bigText(message))
            .setContentIntent(openApp)
            .setOngoing(running || serialPort != null)
            .build()
    }

    private fun closeSerial() {
        running = false
        reader?.interrupt()
        reader = null
        try { serialPort?.close() } catch (_: Exception) {}
        serialPort = null
    }

    override fun onDestroy() {
        closeSerial()
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE)
        else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        super.onDestroy()
    }
}

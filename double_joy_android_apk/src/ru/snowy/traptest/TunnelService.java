package ru.snowy.traptest;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.VpnService;
import android.os.Build;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

import hev.htproxy.TProxyService;
import ru.doublejoy.solver.MainActivity;

/**
 * Minimal VpnService test tunnel:
 *   game traffic -> tun -> hev-socks5-tunnel (lwIP) -> local SocksServer (log + splice).
 * Goal of the test: check whether the game lets the player into the mini-game
 * while a VPN is up inside the emulator (BlueStacks), where PCAPdroid fails.
 */
public class TunnelService extends VpnService {
    static final String ACTION_START = "ru.snowy.traptest.START";
    static final String ACTION_STOP = "ru.snowy.traptest.STOP";
    private static final String TAG = "traptest";
    private static final String CHANNEL_ID = "traptest_vpn";
    private static final int NOTIF_ID = 1;

    private static final int SOCKS_PORT = 1080;
    private static final int MTU = 1500;
    private static final String TUN_IPV4 = "198.18.0.1";
    private static final String TUN_IPV6 = "fc00::1";
    private static final String MAPPED_DNS = "198.18.0.2";

    /** Set by MainActivity to mirror log lines into the UI. */
    static volatile Consumer<String> logListener;
    static volatile boolean running;

    private ParcelFileDescriptor vpnInterface;
    private SocksServer socksServer;
    private final Object lock = new Object();
    private volatile boolean stopRequested;
    // Старт и стоп выполняются на одном control-потоке, строго по очереди,
    // и никогда на главном потоке. Раньше stopAll() вызывался из
    // onStartCommand (главный поток UI) и блокировал его на всё время
    // остановки нативного туннеля и закрытия сокетов — кнопка «Стоп»
    // зависала, приложение выглядело зависшим.
    private final ExecutorService control = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "vpn-control");
        t.setDaemon(true);
        return t;
    });
    private final AtomicBoolean stopping = new AtomicBoolean(false);

    static void log(String msg) {
        Log.i(TAG, msg);
        Consumer<String> l = logListener;
        if (l != null) {
            try {
                l.accept(msg);
            } catch (Throwable ignored) {
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            running = false;
            control.execute(this::stopAll);
            return START_NOT_STICKY;
        }
        // Старт ставится в ту же control-очередь: если стоп ещё идёт,
        // старт выполнится после него, а не одновременно.
        control.execute(this::startInternal);
        return START_STICKY;
    }

    private void startInternal() {
        synchronized (lock) {
            if (running || socksServer != null) {
                log("capture уже запущен или ещё останавливается — повторный старт пропущен");
                return;
            }
            stopRequested = false;
        }
        try {
            socksServer = new SocksServer(this, TunnelService::log);
            socksServer.setLogFile(new File(getFilesDir(), "traffic.log"));
            socksServer.start(SOCKS_PORT);
            log("SOCKS5 listen 127.0.0.1:" + SOCKS_PORT);

            Builder builder = new Builder()
                    .setSession("traptest")
                    .setMtu(MTU)
                    .addAddress(TUN_IPV4, 32)
                    .addRoute("0.0.0.0", 0)
                    .addDnsServer(MAPPED_DNS)
                    .addAddress(TUN_IPV6, 128)
                    .addRoute("::", 0);
            try {
                builder.addDisallowedApplication(getPackageName());
            } catch (Exception ignored) {
            }

            ParcelFileDescriptor pfd = builder.establish();
            if (pfd == null) {
                log("ERROR: VPN establish failed (permission?)");
                failStop();
                return;
            }
            vpnInterface = pfd;
            if (stopRequested) {
                stopAll();
                return;
            }

            File config = new File(getFilesDir(), "tun2socks.yml");
            try (FileOutputStream fos = new FileOutputStream(config)) {
                fos.write(buildTunnelConfig().getBytes(StandardCharsets.UTF_8));
            }

            boolean started = TProxyService.TProxyStartService(config.getAbsolutePath(), pfd.getFd());
            if (!started) {
                log("ERROR: hev-socks5-tunnel failed to start");
                failStop();
                return;
            }
            running = true;
            log("VPN UP. Теперь открой мини-игру.");
            startForegroundCompat();
        } catch (Throwable t) {
            log("ERROR start: " + t);
            failStop();
        }
    }

    private String buildTunnelConfig() {
        return "tunnel:\n"
                + "  mtu: " + MTU + "\n"
                + "  ipv4: " + TUN_IPV4 + "\n"
                + "  ipv6: '" + TUN_IPV6 + "'\n"
                + "socks5:\n"
                + "  port: " + SOCKS_PORT + "\n"
                + "  address: 127.0.0.1\n"
                + "  udp: 'udp'\n"
                + "mapdns:\n"
                + "  address: " + MAPPED_DNS + "\n"
                + "  port: 53\n"
                + "  network: 100.64.0.0\n"
                + "  netmask: 255.192.0.0\n"
                + "  cache-size: 10000\n"
                + "misc:\n"
                + "  connect-timeout: 60000\n"
                + "  log-level: warn\n";
    }

    private void startForegroundCompat() {
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID, "Перехват трафика", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(ch);
        }
        Intent stopIntent = new Intent(this, TunnelService.class).setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(
                this, 0, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Intent openIntent = new Intent(this, MainActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(
                this, 0, openIntent, PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);

        Notification.Builder nb = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification notif = nb
                .setContentTitle("Трафик-тест включён")
                .setContentText("Нажми, чтобы открыть журнал")
                .setSmallIcon(android.R.drawable.stat_sys_upload)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(null, "Стоп", stopPi).build())
                .build();

        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Throwable t) {
            log("startForeground failed: " + t.getMessage());
        }
    }

    private void failStop() {
        stopAll();
    }

    private void stopAll() {
        if (!stopping.compareAndSet(false, true)) {
            return;
        }
        try {
            stopRequested = true;
            running = false;
            // Повторный stopAll() из onDestroy после остановки по кнопке
            // не должен писать вторую строку "VPN STOP." в лог.
            boolean hadWork = vpnInterface != null || socksServer != null;
            // Сначала закрываем tun-интерфейс: нативный hev-поток висит
            // в read(fd) туннеля, и TProxyStopService() без этого может
            // ждать его бесконечно. Раньше close() был последним шагом.
            if (vpnInterface != null) {
                try {
                    vpnInterface.close();
                } catch (Throwable ignored) {
                }
                vpnInterface = null;
            }
            try {
                if (TProxyService.TProxyIsRunning()) {
                    // Нативный стоп hev может висеть (tun/read уже закрыты,
                    // но сторожевой поток не гарантированно выходит).
                    // Раньше это блокировало vpn-control навсегда: соксы
                    // не останавливались, повторный старт молча игнорилcя.
                    // Даём нативному стопу 8 секунд в отдельном потоке.
                    Thread hevStop = new Thread(() -> {
                        try {
                            TProxyService.TProxyStopService();
                        } catch (Throwable ignored2) {
                        }
                    }, "hev-stop");
                    hevStop.setDaemon(true);
                    hevStop.start();
                    hevStop.join(8000);
                    if (hevStop.isAlive()) {
                        log("WARN: TProxyStopService не завершился за 8 с, продолжаю остановку насильно");
                    }
                }
            } catch (Throwable ignored) {
            }
            if (socksServer != null) {
                try {
                    socksServer.stop();
                } catch (Throwable ignored) {
                }
                socksServer = null;
            }
            try {
                stopForeground(true);
            } catch (Throwable ignored) {
            }
            if (hadWork) {
                log("VPN STOP.");
            }
            stopSelf();
        } finally {
            stopping.set(false);
        }
    }

    @Override
    public void onRevoke() {
        log("VPN revoked by system");
        try {
            control.execute(this::stopAll);
        } catch (Throwable ignored) {
        }
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        try {
            control.execute(this::stopAll);
        } catch (Throwable ignored) {
        }
        control.shutdown();
        super.onDestroy();
    }
}

package com.kuronami.mapartmaker.client;

import com.kuronami.mapartmaker.network.MapArtFeedbackPayload;
import com.kuronami.mapartmaker.network.ModNetwork;

import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * 直近の生成結果を1件だけ保持する。開いている画面が無い時に届いても捨てず、
 * 次に画面が開いた時に読めるようにするための最小の受け皿。
 *
 * <p>専用サーバー側でもこのクラスはロードされるため、クライアント専用クラスに
 * 依存しない。クライアント側の再取得は {@link BooleanSupplier} として外から渡される。
 */
public final class MapArtFeedbackHolder {

    private static volatile Component message = Component.empty();
    private static volatile boolean success;
    private static final AtomicReference<BooleanSupplier> pendingUrlFallback = new AtomicReference<>();

    private MapArtFeedbackHolder() {
    }

    public static void accept(MapArtFeedbackPayload payload) {
        BooleanSupplier fallback = pendingUrlFallback.getAndSet(null);
        if (!payload.success() && isRateLimitedFeedback(payload.message())
                && fallback != null && fallback.getAsBoolean()) {
            // The client-side fetch has taken over; keep the screen blank until it reports back.
            clear();
            return;
        }
        accept(payload.success(), payload.message());
    }

    /** For feedback that never reaches the server, such as a file-drop that failed to decode locally. */
    public static void accept(boolean isSuccess, Component newMessage) {
        message = newMessage;
        success = isSuccess;
    }

    static boolean isRateLimitedFeedback(Component message) {
        if (message.getContents() instanceof TranslatableContents contents
                && ModNetwork.RATE_LIMITED_KEY.equals(contents.getKey())) {
            return true;
        }
        // v1.0.0 servers send the raw FetchException text as a literal.
        return message.getString().equals("the server answered 429");
    }

    public static void setPendingUrlFallback(BooleanSupplier fallback) {
        pendingUrlFallback.set(fallback);
    }

    public static void clearPendingUrlFallback() {
        pendingUrlFallback.set(null);
    }

    public static Component message() {
        return message;
    }

    public static boolean success() {
        return success;
    }

    public static void clear() {
        message = Component.empty();
        success = false;
    }
}

package android.hardware.display;

/**
 * 仅用于编译期的桩类，运行期由 boot classpath 里的真实现覆盖——所以它只 compileOnly，
 * 不会被打进 APK。
 *
 * 为什么工程里需要它：`IVirtualDisplayCallback` 是 @hide，android.jar 里没有（实测 android-36
 * 与 android-37.0 都只带 VirtualDisplayConfig）。而 adb shell 身份建可信副屏必须给框架一个
 * callback，只能 extends 它的 Stub；照探测期的做法写一个空壳，
 * onTransact 由框架那份提供，回调实测能进得来（eta-vdH 的日志里就有 [cb] onResumed）。
 *
 * 方法清单必须与框架一致吗：不必须。交易码由运行期那份 Stub 的 onTransact 决定，桩在这里只
 * 承担"让子类能编译"这一件事。
 */
public interface IVirtualDisplayCallback extends android.os.IInterface {
    void onPaused();

    void onResumed();

    void onStopped();

    abstract class Stub extends android.os.Binder implements IVirtualDisplayCallback {
        private static final String DESCRIPTOR = "android.hardware.display.IVirtualDisplayCallback";

        public Stub() {
            attachInterface(this, DESCRIPTOR);
        }

        public static IVirtualDisplayCallback asInterface(android.os.IBinder obj) {
            return null;
        }

        @Override
        public android.os.IBinder asBinder() {
            return this;
        }
    }
}

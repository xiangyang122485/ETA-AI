# 常见异常速查

| 异常 | 常见原因 | 先检查 |
| --- | --- | --- |
| `NullPointerException` | 对象未初始化、生命周期结束后仍在使用、`lateinit` 未赋值 | 堆栈中应用代码那一行用到的每个对象 |
| `IllegalStateException: Fragment not attached` | 异步回调返回时 Fragment 已销毁 | 回调里是否先检查 `isAdded` 或改用 `viewLifecycleOwner` |
| `NetworkOnMainThreadException` | 在主线程发网络请求 | 请求是否放进协程的 `Dispatchers.IO` |
| `CalledFromWrongThreadException` | 在后台线程更新界面 | 切回主线程再更新 |
| `OutOfMemoryError` | 大图未缩放、缓存无上限、内存泄漏 | 位图尺寸、缓存大小、是否持有 Activity 引用 |
| `SecurityException` | 缺少权限或运行时权限未授予 | 清单声明与运行时授权结果 |
| `ActivityNotFoundException` | 目标应用不存在或 Intent 写错 | 先用 `resolveActivity` 或捕获异常 |
| `ForegroundServiceStartNotAllowedException` | Android 12 起后台启动前台服务受限 | 启动时机与前台服务类型声明 |
| `ANR` | 主线程执行耗时操作、锁等待、广播处理过久 | `traces` 里主线程卡在哪一行 |
| `signal 11 (SIGSEGV)` | 原生代码访问非法内存 | `backtrace` 中第一个属于应用的 `.so` |

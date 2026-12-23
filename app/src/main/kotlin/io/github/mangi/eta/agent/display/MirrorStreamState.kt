package io.github.mangi.eta.agent.display

/**
 * 观看页的画面此刻走哪条路。
 *
 * `OFF`＝这一页没在推流（还没挂上面，或者已经收回）；`ATTACHING`＝面交出去了、等设备侧回执和
 * **第一帧真实画面**；`LIVE`＝设备侧正把虚拟屏直接合成到这一页的面上，而且这一页已经真收到过帧；
 * `FAILED`＝这一次没成，页面继续用逐帧截屏。
 *
 * 为什么 LIVE 要等帧：账本写 `surface:stream` 只说明持有者换面的 binder 调用没抛。合成器只在
 * 内容变化时出帧（实测空屏/静止画面 0 帧），所以"换上了"和"有画面"是两件事，前者不能当后者用。
 *
 * 只有 `LIVE` 才允许停掉取帧循环——其余三种状态都必须保留那条"慢但有"的路。
 */
internal enum class MirrorStreamState { OFF, ATTACHING, LIVE, FAILED }

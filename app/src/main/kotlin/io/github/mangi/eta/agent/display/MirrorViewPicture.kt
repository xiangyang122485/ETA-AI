package io.github.mangi.eta.agent.display

/**
 * 用户眼前那幅画面属于哪块屏、有多大——逐帧截屏和推流两条路都归到这一种说法。
 *
 * 触点换算与"写字进去"只认两件事：这幅画面拍自哪块屏、它的宽高。以前这两件事只能从截屏位图上读，
 * 于是"没有位图"就等于"不能操作"；画面改成持有者直接往这块面上合成之后，位图根本不存在，
 * 再用位图当门槛就等于把推流这一档的触控整个关掉。屏号仍是硬前提：对不上就不送。
 */
internal data class MirrorViewPicture(
    val displayId: Int,
    val width: Int,
    val height: Int,
    val identity: VirtualDisplayIdentity? = null,
)

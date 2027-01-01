package app.daiyu.android.ui.screens.chat.conversation

/** A decision is a sequence of live reads, not a Boolean captured at launch.
 * A covered or detached reader does not subscribe to later gates or geometry. */
internal interface FollowAuthority {
    val exiting: Boolean
    val retaining: Boolean
    val replacing: Boolean
    val initial: Boolean
    val active: Boolean
    val resumed: Boolean
    val following: Boolean
    val dragging: Boolean
    val hasTail: Boolean
    val requestPending: Boolean
    val migrating: Boolean
    val anchored: Boolean

    fun canFollowBottom(): Boolean = !exiting && !retaining && !replacing && !initial &&
        active && resumed && following && !dragging && hasTail && !requestPending && !migrating && !anchored

    fun owns(visit: FollowVisit, current: FollowVisit, epoch: Long, gesture: Long): Boolean =
        current === visit && visit.matches(epoch, gesture) && canFollowBottom()
}

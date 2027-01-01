package app.daiyu.android.ui.screens.chat.conversation

import androidx.compose.ui.layout.LayoutCoordinates

/** Physical bounds only, evaluated at the actual placement or draw. A projection
 * is borrowed for one descent, never a grant to admit a row or publish progress.
 * In particular there is no viewport writer, scroll state, cursor or typing API. */
internal interface TableViewportBounds {
    fun tableRoot(host: LayoutCoordinates): LayoutCoordinates
    fun detachedList(list: LayoutCoordinates): Boolean
    fun protectsBelow(list: LayoutCoordinates, table: LayoutCoordinates, rowTop: Int,
        projectedTop: Float = Float.NaN,
    ): Boolean
    fun whollyAboveViewport(coordinates: LayoutCoordinates?, height: Int,
        host: LayoutCoordinates? = null, projectedTop: Float = Float.NaN,
    ): Boolean
    fun availableHeight(coordinates: LayoutCoordinates?): Float
}

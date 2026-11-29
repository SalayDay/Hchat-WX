package h.Hchat.hooks.items.bottombar

import org.junit.Assert.assertEquals
import org.junit.Test

class BottomBarScrollGestureTest {
    @Test fun swipingUpFarEnoughHidesTheBar() {
        val gesture = BottomBarScrollGesture(hideThresholdPx = 30f, showThresholdPx = 30f)
        gesture.onDown(500f)
        assertEquals(BottomBarScrollGesture.Action.NONE, gesture.onMove(490f))
        assertEquals(BottomBarScrollGesture.Action.HIDE, gesture.onMove(460f))
    }

    @Test fun swipingDownBringsTheBarBack() {
        val gesture = BottomBarScrollGesture(hideThresholdPx = 30f, showThresholdPx = 30f)
        gesture.onDown(200f)
        gesture.onMove(150f)
        assertEquals(BottomBarScrollGesture.Action.SHOW, gesture.onMove(210f))
    }

    @Test fun liftingTheFingerAlwaysShowsTheBar() {
        val gesture = BottomBarScrollGesture(hideThresholdPx = 30f, showThresholdPx = 30f)
        gesture.onDown(400f)
        gesture.onMove(360f)
        assertEquals(BottomBarScrollGesture.Action.SHOW, gesture.onUp())
    }

    @Test fun moveWithoutDownIsTreatedAsANewBaseline() {
        val gesture = BottomBarScrollGesture(hideThresholdPx = 10f, showThresholdPx = 10f)
        // DOWN 被子 View 消费时只能收到 MOVE：第一下只当起点，不能误收起。
        assertEquals(BottomBarScrollGesture.Action.NONE, gesture.onMove(800f))
        assertEquals(BottomBarScrollGesture.Action.NONE, gesture.onMove(795f))
        assertEquals(BottomBarScrollGesture.Action.HIDE, gesture.onMove(780f))
    }

    @Test fun smallJitterNeverTriggersAnAction() {
        val gesture = BottomBarScrollGesture(hideThresholdPx = 40f, showThresholdPx = 40f)
        gesture.onDown(300f)
        repeat(20) { index ->
            assertEquals(BottomBarScrollGesture.Action.NONE, gesture.onMove(300f + (index % 2)))
        }
    }

    @Test fun resetDropsAnInFlightGesture() {
        val gesture = BottomBarScrollGesture(hideThresholdPx = 10f, showThresholdPx = 10f)
        gesture.onDown(300f)
        gesture.onMove(280f)
        gesture.reset()
        assertEquals(BottomBarScrollGesture.Action.NONE, gesture.onMove(260f))
    }
}

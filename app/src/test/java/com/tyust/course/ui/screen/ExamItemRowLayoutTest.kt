package com.tyust.course.ui.screen

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [32], application = Application::class, qualifiers = "w420dp-h800dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ExamItemRowLayoutTest {
    @get:Rule val compose = createComposeRule()

    @Test fun longExamBadgeWrapsBelowCourseNameWithoutTruncatingCourse() {
        val examName = "2026-2027学年第1学期期末考试（公共课）"
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(360.dp)) {
                    ExamItemRow(
                        ExamItemUi(
                            courseName = "大学物理",
                            examTime = "未放开不可查",
                            location = "九龙湖校区 未放开不可查",
                            seatNumber = "",
                            examName = examName,
                            teacher = "程康"
                        )
                    )
                }
            }
        }

        val courseNode = compose.onNodeWithText("大学物理", useUnmergedTree = true).assertIsDisplayed()
        val badgeNode = compose.onNodeWithText(examName, useUnmergedTree = true).assertIsDisplayed()

        val layouts = mutableListOf<TextLayoutResult>()
        courseNode.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        assertEquals(1, layouts.size)
        val layout = layouts[0]
        val courseBounds = courseNode.getUnclippedBoundsInRoot()
        val badgeBounds = badgeNode.getUnclippedBoundsInRoot()
        assertFalse(
            "Course was ellipsized! constraints=${layout.layoutInput.constraints} size=${layout.size} lines=${layout.lineCount} course=$courseBounds badge=$badgeBounds",
            layout.isLineEllipsized(0)
        )
        assertTrue("Expected full 4-char course width >= 60dp, got $courseBounds", courseBounds.right - courseBounds.left >= 60.dp)
        assertEquals(1, layout.lineCount)
        assertTrue("Expected long badge to wrap below course name: course=$courseBounds badge=$badgeBounds", badgeBounds.top >= courseBounds.bottom)
        assertTrue("Expected badge to stay within card width: badge=$badgeBounds", badgeBounds.right <= 360.dp)
    }

    @Test fun shortExamBadgeStaysOnSameRowAsCourseName() {
        compose.setContent {
            MaterialTheme {
                Box(Modifier.width(360.dp)) {
                    ExamItemRow(
                        ExamItemUi(
                            courseName = "操作系统",
                            examTime = "2026-06-18 09:00-11:00",
                            location = "博学楼 B301",
                            seatNumber = "18",
                            examName = "期末考试",
                            teacher = "叶星河"
                        )
                    )
                }
            }
        }

        val courseBounds = compose.onNodeWithText("操作系统", useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
        val badgeBounds = compose.onNodeWithText("期末考试", useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue("Expected short badge to stay to the right of course name", badgeBounds.left > courseBounds.right)
        assertTrue("Expected short badge to share the same row", badgeBounds.top < courseBounds.bottom)
    }
}

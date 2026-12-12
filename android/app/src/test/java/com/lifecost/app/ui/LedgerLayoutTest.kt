package com.lifecost.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w320dp-h640dp-xhdpi")
class LedgerLayoutTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun billActionsAreVisibleAndOnlyExplicitDeleteRequestsDeletion() {
        val actions = mutableListOf<String>()
        compose.setContent {
            ListContent {
                TxRow(
                    sampleBill.copy(categoryName = "工作日通勤和午餐费用", amount = 12345678.99),
                    onEdit = { actions.add("edit") },
                    onCopy = { actions.add("copy") },
                    onDelete = { actions.add("delete") },
                )
            }
        }
        compose.onNodeWithText("Coffee").assertIsDisplayed().performClick()
        assertSeparateButtons("编辑", "复制", "删除")
        compose.onNodeWithText("编辑").performClick()
        compose.onNodeWithText("复制").performClick()
        assertEquals(listOf("edit", "edit", "copy"), actions)
        compose.onNodeWithText("删除").performClick()
        assertEquals("delete", actions.last())
    }

    @Test
    fun inventoryKeepsCheckHistoryAndEditSeparate() {
        val actions = mutableListOf<String>()
        compose.setContent {
            ListContent {
                ItemRow(
                    sampleItem.copy(name = "家庭装牛奶（大瓶）", expireDate = "2026-02-30"),
                    onEdit = { actions.add("edit") },
                    onCheck = { actions.add("check") },
                    onHistory = { actions.add("history") },
                    onDelete = { actions.add("delete") },
                )
            }
        }
        compose.onNodeWithText("到期日期无效，请编辑").assertIsDisplayed()
        assertSeparateButtons("编辑", "盘点", "盘点历史")
        compose.onNodeWithText("编辑").performClick()
        compose.onNodeWithText("盘点").performClick()
        compose.onNodeWithText("盘点历史").performClick()
        compose.onNodeWithContentDescription("删除物品").assertIsDisplayed().performClick()
        assertEquals(listOf("edit", "check", "history", "delete"), actions)
    }

    @Test
    fun typePickerCanFilterAndReturnToAll() {
        val types = mutableListOf<String?>()
        compose.setContent {
            ListContent {
                var selected by remember { mutableStateOf<String?>(null) }
                BillTypePicker(selected, includeAll = true) {
                    selected = it
                    types.add(it)
                }
            }
        }
        compose.onNodeWithText("全部").assertIsSelected()
        for (label in listOf("支出", "收入", "全部")) {
            compose.onNodeWithText(label).assertIsDisplayed().performClick().assertIsSelected()
        }
        assertEquals(listOf("expense", "income", null), types)
    }

    @Test
    fun copySheetPrefillsAndChecksAmountsBeforeSavingANewBill() {
        val initial = sampleBill.toBillDraft(copyDate = "2026-12-12")
        val saved = mutableListOf<BillDraft>()
        compose.setContent {
            LifeCostTheme {
                TransactionSheet(
                    initial, sampleAccounts, sampleCategories, saving = false,
                    onSave = { saved.add(it) }, onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("复制账单").assertIsDisplayed()
        compose.onNodeWithText("账户 · 零钱").assertExists()
        compose.onNodeWithText("Coffee").assertExists()
        compose.onNodeWithText("收入").performClick()
        compose.onNodeWithText("奖金").assertExists()
        compose.onNodeWithText("1234.5").performTextReplacement("1.234")
        compose.onNodeWithText("保存为新账单").assertIsNotEnabled()
        compose.onNodeWithText("1.234").performTextReplacement("19.99")
        compose.onNodeWithText("保存为新账单").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(listOf(initial.copy(type = "income", categoryId = 4, amount = "19.99")), saved)
    }

    @Test
    fun itemSheetKeepsLocalIdentityAndAllowsClearingExpiry() {
        val initial = sampleItem.toItemDraft()
        val saved = mutableListOf<ItemDraft>()
        compose.setContent {
            LifeCostTheme {
                ItemSheet(
                    initial, sampleItemCategories, saving = false,
                    onSave = { saved.add(it) }, onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("编辑物品").assertIsDisplayed()
        compose.onNodeWithText("牛奶").performTextReplacement("鲜牛奶")
        compose.onNodeWithText("2026-12-20").performTextReplacement("2026-13-01")
        compose.onNodeWithText("保存").assertIsNotEnabled()
        compose.onNodeWithText("2026-13-01").performTextReplacement("")
        compose.onNodeWithText("保存").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(listOf(initial.copy(name = "鲜牛奶", expireDate = "")), saved)
    }

    @Test
    fun checkDialogBlocksInvalidValuesAndLocksWhileSaving() {
        val submissions = mutableListOf<Pair<String, String>>()
        compose.setContent {
            LifeCostTheme {
                var saving by remember { mutableStateOf(false) }
                CheckItemDialog(
                    sampleItem, saving,
                    onConfirm = { quantity, date ->
                        submissions.add(quantity to date)
                        saving = true
                    },
                    onDismiss = {},
                )
            }
        }
        compose.onNodeWithText("实际数量").performTextReplacement("-1")
        compose.onNodeWithText("确认盘点").assertIsNotEnabled()
        compose.onNodeWithText("实际数量").performTextReplacement("0")
        compose.onNodeWithText("盘点日期").performTextReplacement("2026-02-29")
        compose.onNodeWithText("确认盘点").assertIsNotEnabled()
        compose.onNodeWithText("盘点日期").performTextReplacement("2024-02-29")
        compose.onNodeWithText("确认盘点").assertIsEnabled().performClick()
        compose.onNodeWithText("保存中…").assertIsNotEnabled()
        compose.onNodeWithText("取消").assertIsNotEnabled()
        assertEquals(listOf("0" to "2024-02-29"), submissions)
    }

    @Composable
    private fun ListContent(content: @Composable () -> Unit) {
        LifeCostTheme {
            Box(Modifier.padding(horizontal = 16.dp)) { content() }
        }
    }

    private fun assertSeparateButtons(vararg labels: String) {
        val bounds = labels.map { label ->
            compose.onNodeWithText(label).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        }
        bounds.zipWithNext().forEach { (previous, next) ->
            assertTrue("$previous overlaps $next", previous.right <= next.left || previous.bottom <= next.top)
        }
    }
}

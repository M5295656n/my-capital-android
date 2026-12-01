package ru.mycapital.app

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBalance
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.mycapital.app.data.AssetEntity
import ru.mycapital.app.data.BrokerAccountAssetEntity
import ru.mycapital.app.data.BrokerAccountCashEntity
import ru.mycapital.app.data.BrokerAccountEntity
import ru.mycapital.app.data.normalizeAssetTicker
import java.util.Locale

@Composable
internal fun AccountsScreen(
    accounts: List<BrokerAccountEntity>,
    accountCash: List<BrokerAccountCashEntity>,
    accountAssets: List<BrokerAccountAssetEntity>,
    assets: List<AssetEntity>,
    operations: List<ru.mycapital.app.data.OperationEntity>,
    payouts: List<ru.mycapital.app.data.PayoutEntity>,
    onSaveAccount: (BrokerAccountEntity) -> Unit,
    modifier: Modifier = Modifier
) {
    var editingAccount by remember { mutableStateOf<BrokerAccountEntity?>(null) }
    val assetsByTicker = remember(assets) {
        assets.groupBy { normalizeAssetTicker(it.ticker) }
            .mapNotNull { (ticker, matches) -> matches.singleOrNull()?.let { ticker to it } }
            .toMap()
    }
    val cashByAccount = remember(accountCash) { accountCash.associateBy { it.accountId } }
    val positionsByAccount = remember(accountAssets) { accountAssets.groupBy { it.accountId } }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("Счета", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
            Text("Раздельные остатки по договорам из импортированных брокерских отчётов.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (accounts.isEmpty()) {
            item {
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Default.AccountBalance, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text("Счета пока не добавлены", fontWeight = FontWeight.SemiBold)
                        Text("Импортируйте отчёт по основному брокерскому счёту или ИИС-3. Приложение создаст карточку договора автоматически.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        } else {
            items(accounts, key = { it.accountId }) { account ->
                val positions = positionsByAccount[account.accountId].orEmpty()
                val cash = cashByAccount[account.accountId]?.balance ?: 0.0
                val positionValue = positions.sumOf { row ->
                    row.quantity * (assetsByTicker[normalizeAssetTicker(row.ticker)]?.currentPrice ?: 0.0)
                }
                val accountOperations = operations.filter { historyAccountId(it) == account.accountId &&
                    (it.operationType == "Покупка" || it.operationType == "Продажа") }
                val realized = calculateRealizedTradingResult(accountOperations)
                val openPositionResult = calculateAccountOpenPositionResult(
                    operations = accountOperations,
                    actualQuantities = positions.associate { normalizeAssetTicker(it.ticker) to it.quantity },
                    currentPrices = positions.associate { row ->
                        normalizeAssetTicker(row.ticker) to (assetsByTicker[normalizeAssetTicker(row.ticker)]?.currentPrice ?: 0.0)
                    }
                )
                val receivedPayouts = payouts.filter {
                    historyAccountId(it.sourceKey) == account.accountId && it.status == "RECEIVED"
                }
                val receivedPayoutIncome = receivedPayouts.sumOf {
                    it.reportedNetAmount ?: (it.totalAmount - it.taxAmount)
                }
                val totalAccountResult = realized.profit + openPositionResult.profit + receivedPayoutIncome
                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(9.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(account.displayName, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                Text(account.accountType, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
                            }
                            IconButton(onClick = { editingAccount = account }) {
                                Icon(Icons.Default.Edit, contentDescription = "Изменить название и тип счёта")
                            }
                        }
                        HorizontalDivider()
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Денежный остаток", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(formatMoney(cash) + " ₽", fontWeight = FontWeight.SemiBold)
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Стоимость бумаг", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(formatMoney(positionValue) + " ₽", fontWeight = FontWeight.SemiBold)
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Всего по договору", fontWeight = FontWeight.SemiBold)
                            Text(formatMoney(cash + positionValue) + " ₽", fontWeight = FontWeight.Bold)
                        }
                        HorizontalDivider()
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Реализованный результат FIFO", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(
                                (if (realized.profit > 0.0) "+" else "") + formatMoney(realized.profit) + " ₽",
                                fontWeight = FontWeight.SemiBold,
                                color = if (realized.profit >= 0.0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Нереализованный результат по известной себестоимости", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
                            Text(
                                (if (openPositionResult.profit > 0.0) "+" else "") + formatMoney(openPositionResult.profit) + " ₽",
                                fontWeight = FontWeight.SemiBold,
                                color = if (openPositionResult.profit >= 0.0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                        }
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Полученные выплаты", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(formatMoney(receivedPayoutIncome) + " ₽", fontWeight = FontWeight.SemiBold)
                        }
                        HorizontalDivider()
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Общий результат по счёту", fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                            Text(
                                (if (totalAccountResult > 0.0) "+" else "") + formatMoney(totalAccountResult) + " ₽",
                                fontWeight = FontWeight.Bold,
                                color = if (totalAccountResult >= 0.0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
                            )
                        }
                        if (realized.unmatchedQuantity > 0.0000001) {
                            Text(
                                "Для расчёта FIFO не хватает истории покупок по ${String.format(Locale("ru", "RU"), "%.4f", realized.unmatchedQuantity)} шт. Результат частичный.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        if (openPositionResult.unmatchedQuantity > 0.0000001) {
                            Text(
                                "Нереализованный результат частичный: история сделок не покрывает остаток по ${String.format(Locale("ru", "RU"), "%.4f", openPositionResult.unmatchedQuantity)} шт. или содержит продажи без соответствующих покупок.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Text(
                            "Общий результат — сумма реализованного результата FIFO, нереализованного результата по известной себестоимости и полученных выплат после налога. При неполной истории он является частичным и не включает неизвестную себестоимость начальных остатков.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text("Позиции: " + positions.size, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        positions.sortedBy { it.ticker }.forEach { row ->
                            val asset = assetsByTicker[row.ticker.uppercase()]
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(row.ticker + " · " + formatQuantity(row.quantity) + " шт.")
                                Text(formatMoney(row.quantity * (asset?.currentPrice ?: 0.0)) + " ₽")
                            }
                        }
                        Text("Идентификатор договора: ••••" + account.accountId.takeLast(4), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        item {
            val unassignedOperations = operations.filter { historyAccountId(it) == null }
            val legacyImportedCount = unassignedOperations.count { it.sourceKey?.startsWith("SBER:", ignoreCase = true) == true }
            val manualOrOtherCount = unassignedOperations.size - legacyImportedCount
            val unassignedReceivedPayouts = payouts.filter {
                historyAccountId(it.sourceKey) == null && it.status == "RECEIVED"
            }
            val unassignedPayoutTotal = unassignedReceivedPayouts.sumOf {
                it.reportedNetAmount ?: (it.totalAmount - it.taxAmount)
            }
            Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(18.dp)) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("История без привязки к счёту", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Text(
                        "Эти записи не удалось достоверно отнести к конкретному договору. Они не включены в результаты отдельных счетов.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Всего операций")
                        Text(unassignedOperations.size.toString(), fontWeight = FontWeight.SemiBold)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Старые импортированные")
                        Text(legacyImportedCount.toString(), fontWeight = FontWeight.SemiBold)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Ручные и прочие")
                        Text(manualOrOtherCount.toString(), fontWeight = FontWeight.SemiBold)
                    }
                    HorizontalDivider()
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Полученные выплаты")
                        Text(unassignedReceivedPayouts.size.toString(), fontWeight = FontWeight.SemiBold)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("Сумма полученных выплат")
                        Text(formatMoney(unassignedPayoutTotal) + " ₽", fontWeight = FontWeight.Bold)
                    }
                    Text(
                        "Неизвестный счёт не назначается автоматически. Просмотрите эти записи в разделах «Операции» и «Выплаты» → «Без привязки к счёту».",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        item {
            Text("Оценка бумаг использует последние общие котировки. Распределение отражает последний импортированный снимок каждого договора; активы без привязки к договору сюда не включены.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    editingAccount?.let { account ->
        var name by remember(account.accountId) { mutableStateOf(account.displayName) }
        var type by remember(account.accountId) { mutableStateOf(account.accountType) }
        AlertDialog(
            onDismissRequest = { editingAccount = null },
            title = { Text("Настроить счёт") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Название") }, singleLine = true)
                    Text("Тип счёта", style = MaterialTheme.typography.labelLarge)
                    listOf("Брокерский счёт", "ИИС-3", "Другой").forEach { option ->
                        FilterChip(selected = type == option, onClick = { type = option }, label = { Text(option) })
                    }
                }
            },
            confirmButton = {
                TextButton(enabled = name.isNotBlank(), onClick = {
                    onSaveAccount(account.copy(displayName = name.trim(), accountType = type))
                    editingAccount = null
                }) { Text("Сохранить") }
            },
            dismissButton = { TextButton(onClick = { editingAccount = null }) { Text("Отмена") } }
        )
    }
}

private fun formatMoney(value: Double): String =
    String.format(Locale("ru", "RU"), "%,.2f", value)

private fun formatQuantity(value: Double): String =
    String.format(Locale("ru", "RU"), "%.4f", value).trimEnd('0').trimEnd(',')

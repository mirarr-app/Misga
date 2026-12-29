package com.miss.ga.ui.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.miss.ga.data.model.SmsMessage
import com.miss.ga.data.util.SearchTextUtils
import com.miss.ga.engine.OtpExtractor
import com.miss.ga.theme.PillShape
import com.miss.ga.theme.SpamCardShape
import com.miss.ga.theme.SpamWarningBorderDark
import com.miss.ga.theme.SpamWarningBorderLight
import com.miss.ga.theme.SpamWarningDark
import com.miss.ga.theme.SpamWarningLight
import com.miss.ga.theme.SpamWarningOnDark
import com.miss.ga.theme.SpamWarningOnLight
import com.miss.ga.theme.TagShape
import com.miss.ga.ui.util.SmsDateFormats
import com.miss.ga.ui.util.contentAware
import com.miss.ga.ui.util.rememberLinkClickHandler
import com.miss.ga.ui.util.rememberLinkedText

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SpamMessagePill(
    message: SmsMessage,
    onRevealToggle: (Boolean) -> Unit,
    onMarkNotSpam: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    isHighlighted: Boolean = false,
    highlightQuery: String = "",
    simSlotNumber: Int? = null,
    useShamsi: Boolean = false,
    onToggleDateFormat: (() -> Unit)? = null,
    isSelectionMode: Boolean = false,
    isSelected: Boolean = false,
    onLongClick: () -> Unit = {},
    onToggleSelect: () -> Unit = {}
) {
    val isDark = isSystemInDarkTheme()
    val bgColor = if (isDark) SpamWarningDark else SpamWarningLight
    val textColor = if (isDark) SpamWarningOnDark else SpamWarningOnLight
    val borderColor = if (isDark) SpamWarningBorderDark else SpamWarningBorderLight
    val emphasized = isHighlighted || isSelected

    var isRevealed by remember(message.isRevealed, isHighlighted) {
        mutableStateOf(if (isHighlighted) true else message.isRevealed)
    }
    val dateText = remember(message.date, useShamsi) { SmsDateFormats.formatDate(message.date, useShamsi) }
    val clockText = remember(message.date) { SmsDateFormats.clock(message.date) }

    Card(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 5.dp),
        shape = SpamCardShape,
        colors = CardDefaults.cardColors(containerColor = bgColor),
        border = if (emphasized) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else BorderStroke(1.dp, borderColor.copy(alpha = 0.6f)),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            // Header Row: Shield Badge + Tag + Reveal Button
            val headerInfo: @Composable (Modifier) -> Unit = { infoModifier ->
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = infoModifier
                        .pointerInput(onLongClick, onToggleSelect, isSelectionMode) {
                            detectTapGestures(
                                onTap = { if (isSelectionMode) onToggleSelect() },
                                onLongPress = { onLongClick() }
                            )
                        }
                ) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(borderColor.copy(alpha = 0.35f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Default.Shield,
                            contentDescription = "Spam Filtered",
                            tint = textColor,
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    Spacer(modifier = Modifier.width(10.dp))

                    Column {
                        Text(
                            text = "Spam Message Filtered",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = textColor
                        )
                        message.matchedRuleName?.let { ruleName ->
                            Surface(
                                shape = TagShape,
                                color = borderColor.copy(alpha = 0.25f),
                                modifier = Modifier.padding(top = 2.dp)
                            ) {
                                Text(
                                    text = "Rule: $ruleName",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = textColor,
                                    fontSize = 10.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                        }
                    }
                }
            }
            val revealButton: @Composable () -> Unit = {
                FilledTonalButton(
                    onClick = {
                        val next = !isRevealed
                        isRevealed = next
                        onRevealToggle(next)
                    },
                    shape = PillShape,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = borderColor.copy(alpha = 0.3f),
                        contentColor = textColor
                    ),
                    modifier = Modifier.heightIn(min = 34.dp)
                ) {
                    Icon(
                        imageVector = if (isRevealed) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = null,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = if (isRevealed) "Hide" else "Reveal",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        softWrap = false
                    )
                }
            }

            BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
                if (maxWidth < 280.dp) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        headerInfo(Modifier.fillMaxWidth())
                        Box(
                            modifier = Modifier.fillMaxWidth(),
                            contentAlignment = Alignment.CenterEnd
                        ) {
                            revealButton()
                        }
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        headerInfo(Modifier.weight(1f))
                        revealButton()
                    }
                }
            }

            // Expandable Message Content & Actions
            AnimatedVisibility(
                visible = isRevealed,
                enter = fadeIn() + expandVertically(
                    animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow)
                ),
                exit = fadeOut() + shrinkVertically(
                    animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMedium)
                )
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 12.dp)
                ) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.95f),
                        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        val linkColor = MaterialTheme.colorScheme.primary
                        val onLinkClick = rememberLinkClickHandler()
                        val linkedBody = rememberLinkedText(
                            text = message.body,
                            linkColor = linkColor,
                            enableLinks = !isSelectionMode,
                            onLinkClick = onLinkClick
                        )
                        val highlightBg = if (isHighlighted) {
                            MaterialTheme.colorScheme.tertiaryContainer
                        } else {
                            MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f)
                        }
                        val highlightTextColor = MaterialTheme.colorScheme.onTertiaryContainer
                        val annotatedBody = remember(linkedBody, highlightQuery, isHighlighted, highlightBg, highlightTextColor) {
                            if (highlightQuery.isBlank()) {
                                linkedBody
                            } else {
                                SearchTextUtils.applySearchHighlights(
                                    source = linkedBody,
                                    query = highlightQuery,
                                    highlightBackground = highlightBg,
                                    highlightTextColor = highlightTextColor,
                                    highlightFontWeight = FontWeight.Bold
                                )
                            }
                        }
                        SelectionContainer {
                            Text(
                                text = annotatedBody,
                                style = MaterialTheme.typography.bodyMedium.contentAware(),
                                color = MaterialTheme.colorScheme.onSurface,
                                lineHeight = 21.sp,
                                modifier = Modifier.padding(12.dp)
                            )
                        }
                    }

                    val otpCode = remember(message.body) { OtpExtractor.extractOtp(message.body) }
                    if (otpCode != null) {
                        Spacer(modifier = Modifier.height(8.dp))
                        OtpCopyButton(otpCode = otpCode)
                    }

                    val financialDetails = remember(message.body) { com.miss.ga.engine.FinancialExtractor.extract(message.body) }
                    if (financialDetails.bankCard != null || financialDetails.sheba != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        FinancialDetailsPills(financialDetails = financialDetails)
                    }

                    Spacer(modifier = Modifier.height(8.dp))

                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                        itemVerticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = dateText,
                                style = MaterialTheme.typography.labelSmall,
                                color = textColor.copy(alpha = 0.7f),
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier
                                    .pointerInput(onToggleDateFormat) {
                                        detectTapGestures(
                                            onTap = if (onToggleDateFormat != null) { { onToggleDateFormat() } } else null
                                        )
                                    }
                                    .padding(horizontal = 2.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = clockText,
                                style = MaterialTheme.typography.labelSmall,
                                color = textColor.copy(alpha = 0.7f),
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                softWrap = false
                            )
                            if (simSlotNumber != null) {
                                Spacer(modifier = Modifier.width(6.dp))
                                SimBadge(slotNumber = simSlotNumber)
                            }
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(2.dp, Alignment.End),
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            TextButton(
                                onClick = onMarkNotSpam,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.CheckCircle,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                    tint = MaterialTheme.colorScheme.primary
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "Not Spam",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.primary,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }

                            TextButton(
                                onClick = onDelete,
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.DeleteOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = "Delete",
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = FontWeight.SemiBold,
                                    color = MaterialTheme.colorScheme.error,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

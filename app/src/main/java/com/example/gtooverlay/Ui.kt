package com.example.gtooverlay

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun CoachOverlay(vm: CoachViewModel, onCaptureClick: () -> Unit) {
    if (!vm.overlayVisible) return

    Card(
        modifier = Modifier.fillMaxWidth().padding(12.dp),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xF0121A16))
    ) {
        Column(Modifier.padding(14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("GTO Coach", color = Color(0xFF6EE7A8), fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Spacer(Modifier.weight(1f))
                val busy = vm.ui is UiState.Busy
                Button(
                    onClick = onCaptureClick,
                    enabled = !busy,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF6EE7A8),
                        contentColor = Color(0xFF06110D)
                    )
                ) {
                    Text(if (busy) "Working\u2026" else "GO", fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(10.dp))

            when (val s = vm.ui) {
                is UiState.Idle -> Text(
                    "Point at the table, then tap GO. One tap reads one frame.",
                    color = Color(0xFFB8C4BD), fontSize = 13.sp
                )
                is UiState.Busy -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(
                        Modifier.size(16.dp), strokeWidth = 2.dp, color = Color(0xFF6EE7A8)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(s.step, color = Color(0xFFB8C4BD), fontSize = 13.sp)
                }
                is UiState.Error -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(s.message, color = Color(0xFFFF8A80), fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(8.dp))
                    OutlinedButton(onClick = onCaptureClick) { Text("Retry") }
                }
                is UiState.Result -> ResultBody(s, onRecompute = vm::recompute, onExplain = vm::explain)
            }
        }
    }
}

@Composable
private fun ResultBody(
    r: UiState.Result,
    onRecompute: (HandState) -> Unit,
    onExplain: () -> Unit
) {
    var hero by remember(r.hand) { mutableStateOf(r.hand.hero_cards.joinToString(" ")) }
    var board by remember(r.hand) { mutableStateOf(r.hand.board.joinToString(" ")) }

    Column(Modifier.heightIn(max = 460.dp).verticalScroll(rememberScrollState())) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = hero, onValueChange = { hero = it },
                label = { Text("Hero") }, singleLine = true,
                modifier = Modifier.weight(1f),
                textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace)
            )
            OutlinedTextField(
                value = board, onValueChange = { board = it },
                label = { Text("Board") }, singleLine = true,
                modifier = Modifier.weight(1.4f),
                textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace)
            )
        }

        Spacer(Modifier.height(10.dp))
        Text(
            "Equity %.1f%%  \u00b7  win %.1f / tie %.1f / lose %.1f".format(
                r.equity.equity * 100, r.equity.winPct * 100,
                r.equity.tiePct * 100, r.equity.losePct * 100
            ),
            color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold
        )
        // Pot odds only matter when there is something to call; a free check shows equity alone.
        if (r.hand.to_call_bb > 0) {
            r.equity.potOdds?.let {
                Text(
                    "Pot odds %.1f%%  \u00b7  to call %.2f bb".format(it * 100, r.hand.to_call_bb),
                    color = Color(0xFF9AA8A0), fontSize = 12.sp
                )
            }
        }
        Text(
            "${r.equity.iterations} sims \u00b7 ${r.equity.elapsedMs} ms \u00b7 pot ${r.hand.pot_bb} bb",
            color = Color(0xFF9AA8A0), fontSize = 11.sp
        )

        if (r.hand.notes.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(r.hand.notes, color = Color(0xFFFFD180), fontSize = 12.sp)
        }

        Spacer(Modifier.height(12.dp))
        Text(r.analysis, color = Color(0xFFDDE7E1), fontSize = 14.sp, lineHeight = 20.sp)

        Spacer(Modifier.height(12.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = {
                onRecompute(r.hand.copy(
                    hero_cards = hero.split(" ", ",").filter { it.isNotBlank() },
                    board = board.split(" ", ",").filter { it.isNotBlank() }
                ))
            }) { Text("Recompute") }

            if (!r.explained) {
                OutlinedButton(onClick = onExplain, enabled = !r.explaining) {
                    if (r.explaining) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (r.explaining) "Explaining\u2026" else "Explain")
                }
            }
        }
    }
}

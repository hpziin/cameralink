package com.cameralink

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CameraLinkTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    var screen by rememberSaveable { mutableStateOf("home") }
                    BackHandler(enabled = screen != "home") { screen = "home" }
                    when (screen) {
                        "share" -> ShareScreen(onBack = { screen = "home" })
                        "receive" -> ReceiveScreen(onBack = { screen = "home" })
                        else -> HomeScreen(
                            onShare = { screen = "share" },
                            onReceive = { screen = "receive" },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HomeScreen(onShare: () -> Unit, onReceive: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(Color(0xFF14213F), Color(0xFF0B0D12), Color(0xFF0B0D12))))
            .statusBarsPadding()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Row3Logo()
        Spacer(Modifier.height(28.dp))
        BigCard(
            emoji = "📡",
            title = "Compartilhar câmera",
            subtitle = "Transmita a câmera frontal e/ou traseira deste celular.",
            highlight = true,
            onClick = onShare,
        )
        Spacer(Modifier.height(14.dp))
        BigCard(
            emoji = "🖥️",
            title = "Receber transmissão",
            subtitle = "Assista a outra câmera CameraLink neste aparelho.",
            highlight = false,
            onClick = onReceive,
        )
        Spacer(Modifier.height(24.dp))
        Text(
            "A câmera e o microfone só são acessados depois da sua autorização e enquanto a transmissão estiver ativa.",
            color = TextMuted,
            fontSize = 13.sp,
        )
    }
}

@Composable
private fun Row3Logo() {
    Column {
        Box(
            Modifier
                .clip(RoundedCornerShape(18.dp))
                .background(Brush.linearGradient(listOf(Blue, BlueDark)))
                .padding(horizontal = 16.dp, vertical = 10.dp)
        ) { Text("🎥", fontSize = 30.sp) }
        Spacer(Modifier.height(14.dp))
        Text(
            buildTitle(),
            fontSize = 38.sp,
            fontWeight = FontWeight.ExtraBold,
            color = Color.White,
        )
        Text("Transforme o celular em uma câmera ao vivo.", color = TextMuted)
    }
}

private fun buildTitle() = androidx.compose.ui.text.buildAnnotatedString {
    append("Camera")
    pushStyle(androidx.compose.ui.text.SpanStyle(color = Blue))
    append("Link")
    pop()
}

@Composable
private fun BigCard(emoji: String, title: String, subtitle: String, highlight: Boolean, onClick: () -> Unit) {
    val shape = RoundedCornerShape(24.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(if (highlight) Brush.linearGradient(listOf(Blue, BlueDark)) else Brush.linearGradient(listOf(Panel, Panel)))
            .border(1.dp, if (highlight) Color.Transparent else Line, shape)
            .clickable(onClick = onClick)
            .padding(22.dp),
    ) {
        Text(emoji, fontSize = 30.sp)
        Spacer(Modifier.height(8.dp))
        Text(title, fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Color.White)
        Text(subtitle, color = if (highlight) Color(0xFFD6E4FF) else TextMuted, fontSize = 14.sp)
    }
}

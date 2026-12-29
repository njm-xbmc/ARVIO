package com.arflix.tv.b2b

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.arflix.tv.R
import kotlinx.coroutines.launch

private val Violet = Color(0xFF8B5CF6)
private val Pink = Color(0xFFEC4899)
private val Night = Brush.linearGradient(listOf(Color(0xFF0B0716), Color(0xFF1A0F2E), Color(0xFF2A0F2A)))

/**
 * B2B ARVIO: the panel's sign-in before the app, and the "subscription ended" / "device blocked" screens.
 * A build without a panel (no assets/b2b/panel.json) goes straight to the app.
 */
@Composable
fun B2BGate(content: @Composable () -> Unit) {
    if (!B2B.enabled) { content(); return }
    val signedIn by B2B.signedIn.collectAsState()
    val stopped by B2B.stopped.collectAsState()
    when {
        stopped != null -> StoppedScreen(stopped!!)
        signedIn -> content()
        else -> SignInScreen()
    }
}

@Composable
private fun Backdrop(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize().background(Night), contentAlignment = Alignment.Center) { content() }
}

@Composable
private fun Brand() {
    Image(painterResource(R.drawable.b2b_logo), contentDescription = null, modifier = Modifier.size(84.dp))
    Spacer(Modifier.height(14.dp))
    Text("B2B ARVIO", color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
}

@Composable
private fun SignInScreen() {
    val scope = rememberCoroutineScope()
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val outMessage by B2B.signedOutMessage.collectAsState()
    var error by remember { mutableStateOf<String?>(null) }
    val first = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { first.requestFocus() } }
    fun go() {
        if (busy) return
        if (user.isBlank() || pass.isEmpty()) { error = "Enter your username and password."; return }
        busy = true; error = null
        scope.launch {
            error = B2B.login(user, pass)
            busy = false
        }
    }
    val colors = OutlinedTextFieldDefaults.colors(
        focusedTextColor = Color.White, unfocusedTextColor = Color.White,
        focusedBorderColor = Pink, unfocusedBorderColor = Color.White.copy(alpha = 0.35f),
        focusedLabelColor = Pink, unfocusedLabelColor = Color.White.copy(alpha = 0.7f), cursorColor = Pink,
    )
    Backdrop {
        Column(
            Modifier.widthIn(max = 440.dp).fillMaxWidth().verticalScroll(rememberScrollState()).padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Brand()
            Spacer(Modifier.height(6.dp))
            Text("Sign in with the details from your provider", color = Color.White.copy(alpha = 0.7f), fontSize = 15.sp,
                textAlign = TextAlign.Center)
            Spacer(Modifier.height(24.dp))
            OutlinedTextField(
                value = user, onValueChange = { user = it }, label = { Text("Username") }, singleLine = true,
                colors = colors, shape = RoundedCornerShape(14.dp),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Next),
                modifier = Modifier.fillMaxWidth().focusRequester(first),
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = pass, onValueChange = { pass = it }, label = { Text("Password") }, singleLine = true,
                colors = colors, shape = RoundedCornerShape(14.dp), visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { go() }),
                modifier = Modifier.fillMaxWidth(),
            )
            (error ?: outMessage)?.let {
                Spacer(Modifier.height(12.dp))
                Text(it, color = Color(0xFFFCA5A5), fontSize = 14.sp, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(20.dp))
            Button(
                onClick = { go() }, enabled = !busy, shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Violet, contentColor = Color.White),
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                if (busy) CircularProgressIndicator(color = Color.White, strokeWidth = 2.dp, modifier = Modifier.size(22.dp))
                else Text("Sign in", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(18.dp))
            Text("Based on ARVIO by ProdigyV21", color = Color.White.copy(alpha = 0.4f), fontSize = 12.sp)
        }
    }
}

@Composable
private fun StoppedScreen(stop: B2B.Stop) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    Backdrop {
        Column(
            Modifier.widthIn(max = 520.dp).padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
        ) {
            Brand()
            Spacer(Modifier.height(22.dp))
            Text(stop.title, color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            Spacer(Modifier.height(10.dp))
            Text(stop.message, color = Color.White.copy(alpha = 0.75f), fontSize = 16.sp, textAlign = TextAlign.Center)
            stop.support?.let {
                Spacer(Modifier.height(8.dp))
                Text(it, color = Pink, fontSize = 15.sp, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(22.dp))
            Button(
                onClick = { busy = true; scope.launch { B2B.check(); busy = false } }, enabled = !busy,
                shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Violet, contentColor = Color.White),
            ) { Text(if (busy) "Checking…" else "Try again") }
            Spacer(Modifier.height(10.dp))
            Button(
                onClick = { B2B.signOut() }, shape = RoundedCornerShape(14.dp),
                colors = ButtonDefaults.buttonColors(containerColor = Color.White.copy(alpha = 0.12f), contentColor = Color.White),
            ) { Text("Sign in with another account") }
        }
    }
}

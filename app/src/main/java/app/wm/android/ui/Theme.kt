package app.wm.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.ExperimentalTextApi
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.wm.android.R

val Paper = Color(0xFFE4E8E3)
val Ink = Color(0xFF17211F)
val Quiet = Color(0xFF4C5854)
val Hairline = Color(0xFFC6CEC7)
val Green = Color(0xFF0B5F55)
val Amber = Color(0xFFF5C84C)
val Coral = Color(0xFFF3B8A4)

@OptIn(ExperimentalTextApi::class)
private fun onest(w: Int) = Font(R.font.onest, FontWeight(w), variationSettings = FontVariation.Settings(FontVariation.weight(w)))
val Onest = FontFamily(onest(400), onest(500), onest(700))

val Title = TextStyle(fontFamily = Onest, fontWeight = FontWeight.Bold, fontSize = 36.sp, lineHeight = 40.sp)
val Heading = TextStyle(fontFamily = Onest, fontWeight = FontWeight.Bold, fontSize = 32.sp, lineHeight = 36.sp)
val Section = TextStyle(fontFamily = Onest, fontWeight = FontWeight.Bold, fontSize = 20.sp, lineHeight = 24.sp)
val Body = TextStyle(fontFamily = Onest, fontSize = 17.sp, lineHeight = 24.sp)
val Small = TextStyle(fontFamily = Onest, fontSize = 14.sp, lineHeight = 19.sp)
val Strong = Body.copy(fontWeight = FontWeight.Medium)

@Composable
fun WmTheme(content: @Composable () -> Unit) = MaterialTheme(
    colorScheme = lightColorScheme(primary = Green, background = Paper, surface = Paper, onBackground = Ink, onSurface = Ink, outline = Ink),
    content = content
)

@Composable
fun BigButton(text: String, outlined: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
    val m = Modifier.fillMaxWidth().heightIn(min = 56.dp)
    val shape = RoundedCornerShape(28.dp)
    if (outlined) OutlinedButton(onClick, m, enabled, shape, ButtonDefaults.outlinedButtonColors(contentColor = Ink), border = BorderStroke(2.dp, Ink)) { Text(text, style = Strong) }
    else Button(onClick, m, enabled, shape, ButtonDefaults.buttonColors(containerColor = Ink, contentColor = Color.White)) { Text(text, style = Strong) }
}

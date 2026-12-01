package local.codex.remote.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

object CodexSpacing {
    val grid = 4.dp
    val small = 8.dp
    val compact = 12.dp
    val pageHorizontal = 16.dp
    val comfortable = 20.dp
    val large = 24.dp
    val hairline = Dp.Hairline
}

object CodexShapes {
    val badge = RoundedCornerShape(8.dp)
    val card = RoundedCornerShape(16.dp)
    val field = RoundedCornerShape(16.dp)
    val bubble = field
    val userBubble = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 6.dp)
    val composer = RoundedCornerShape(26.dp)
    val sheet = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    val pill = RoundedCornerShape(999.dp)
}

internal val CodexMaterialShapes = Shapes(
    extraSmall = CodexShapes.badge,
    small = CodexShapes.card,
    medium = CodexShapes.field,
    large = CodexShapes.composer,
    extraLarge = RoundedCornerShape(28.dp),
)

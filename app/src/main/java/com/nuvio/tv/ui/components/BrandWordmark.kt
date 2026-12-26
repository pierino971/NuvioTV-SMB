package com.nuvio.tv.ui.components

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import com.nuvio.tv.core.branding.AppBrandingRepository
import com.nuvio.tv.core.branding.EffectiveBrandWordmarkMode
import com.nuvio.tv.core.branding.rememberAppBrandingState
import com.nuvio.tv.core.branding.resolveEffectiveWordmarkMode
import com.nuvio.tv.ui.theme.NuvioTheme
import com.nuvio.tv.ui.theme.brandWordmarkResource

@Composable
fun BrandWordmark(
    modifier: Modifier = Modifier,
    contentDescription: String? = null,
    contentScale: ContentScale = ContentScale.Fit,
    alpha: Float = 1f,
    drawableOverride: Int? = null
) {
    val branding = rememberAppBrandingState()
    val customBitmap = remember(branding.customLogoPath, branding.logoVersion) {
        if (branding.hasCustomLogo) AppBrandingRepository.currentCustomLogoBitmap() else null
    }
    val mode = resolveEffectiveWordmarkMode(branding, customLogoAvailable = customBitmap != null)

    when (mode) {
        EffectiveBrandWordmarkMode.CUSTOM_IMAGE -> {
            if (customBitmap != null) {
                Image(
                    bitmap = customBitmap.asImageBitmap(),
                    contentDescription = contentDescription ?: branding.effectiveAppName,
                    modifier = modifier,
                    contentScale = contentScale,
                    alpha = alpha
                )
            }
        }
        EffectiveBrandWordmarkMode.TEXT_WORDMARK -> {
            Box(modifier = modifier, contentAlignment = Alignment.CenterStart) {
                Text(
                    text = branding.effectiveAppName,
                    color = Color.White.copy(alpha = alpha),
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        EffectiveBrandWordmarkMode.DEFAULT_LOGO -> {
            Image(
                painter = painterResource(id = drawableOverride ?: NuvioTheme.currentTheme.brandWordmarkResource),
                contentDescription = contentDescription ?: branding.effectiveAppName,
                modifier = modifier.fillMaxHeight(),
                contentScale = contentScale,
                alpha = alpha
            )
        }
    }
}

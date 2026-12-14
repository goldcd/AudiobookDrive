package com.goldcd.audiobookdrive.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import coil.size.Size
import com.goldcd.audiobookdrive.model.AudiobookEntry
import java.io.File
import kotlin.math.abs

@Composable
fun BookCoverArtwork(
    book: AudiobookEntry,
    coverFile: File?,
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 16.dp,
    compact: Boolean = false
) {
    val shape = RoundedCornerShape(cornerRadius)
    val gradientColors = remember(book.id) {
        val palettes = listOf(
            listOf(Color(0xFF1E3A5F), Color(0xFF2B6CB0)),
            listOf(Color(0xFF4C1D95), Color(0xFF7C3AED)),
            listOf(Color(0xFF134E4A), Color(0xFF0D9488)),
            listOf(Color(0xFF7C2D12), Color(0xFFD97706)),
            listOf(Color(0xFF312E81), Color(0xFF4338CA))
        )
        palettes[abs(book.id.hashCode()) % palettes.size]
    }

    Box(
        modifier = modifier
            .clip(shape)
            .background(Brush.linearGradient(gradientColors)),
        contentAlignment = Alignment.Center
    ) {
        if (coverFile != null && coverFile.exists()) {
            val context = LocalContext.current
            val request = remember(coverFile.absolutePath, coverFile.length(), compact) {
                ImageRequest.Builder(context)
                    .data(coverFile)
                    .memoryCacheKey("${coverFile.name}_${coverFile.length()}_${compact}")
                    .crossfade(true)
                    .apply {
                        if (!compact) {
                            size(Size.ORIGINAL)
                        }
                    }
                    .build()
            }
            AsyncImage(
                model = request,
                contentDescription = "${book.title} cover",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
        } else {
            if (compact) {
                Icon(
                    imageVector = Icons.Default.Headphones,
                    contentDescription = null,
                    tint = Color.White.copy(alpha = 0.9f),
                    modifier = Modifier.size(22.dp)
                )
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(20.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = Icons.Default.Headphones,
                        contentDescription = null,
                        tint = Color.White.copy(alpha = 0.75f),
                        modifier = Modifier.size(32.dp)
                    )
                    Text(
                        text = book.title,
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        textAlign = TextAlign.Center,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = book.author,
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color.White.copy(alpha = 0.85f),
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}

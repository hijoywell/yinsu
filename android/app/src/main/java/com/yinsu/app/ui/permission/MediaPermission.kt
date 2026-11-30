package com.yinsu.app.ui.permission

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat

/**
 * 媒体权限请求。Android 13+ 用 READ_MEDIA_IMAGES/VIDEO，以下用 READ_EXTERNAL_STORAGE。
 */
@Composable
fun rememberMediaPermission(): MediaPermissionState {
    val context = LocalContext.current
    val mediaPermissions = remember {
        if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
            )
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }
    val requestPermissions = remember {
        if (Build.VERSION.SDK_INT >= 29) {
            mediaPermissions + Manifest.permission.ACCESS_MEDIA_LOCATION
        } else {
            mediaPermissions
        }
    }
    var granted by remember {
        mutableStateOf(
            mediaPermissions.all {
                ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
            },
        )
    }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        granted = mediaPermissions.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }
    return remember(granted) {
        MediaPermissionState(
            granted = granted,
            request = { launcher.launch(requestPermissions) },
        )
    }
}

data class MediaPermissionState(
    val granted: Boolean,
    val request: () -> Unit,
)

/**
 * 权限申请卡片。放在本地图库空状态里，用户点击后弹系统授权框。
 */
@Composable
fun MediaPermissionCard(onRequest: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            "需要访问手机相册",
            style = MaterialTheme.typography.titleMedium,
            color = cs.onSurface,
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "授予权限后可以在这里浏览本地照片和视频",
            style = MaterialTheme.typography.bodySmall,
            color = cs.outline,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
        Spacer(Modifier.height(18.dp))
        Button(
            onClick = onRequest,
            shape = RoundedCornerShape(100.dp),
        ) {
            Text("授予权限", fontSize = 14.sp, fontWeight = FontWeight.Medium)
        }
    }
}

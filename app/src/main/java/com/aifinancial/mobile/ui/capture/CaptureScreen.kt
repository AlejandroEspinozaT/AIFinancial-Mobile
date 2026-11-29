package com.aifinancial.mobile.ui.capture

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aifinancial.mobile.core.queue.PendingDocument
import com.aifinancial.mobile.core.queue.PendingDocumentStatus

@Composable
fun CaptureScreen(viewModel: CaptureViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val queue by viewModel.queue.collectAsStateWithLifecycle()

    val captureLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        viewModel.onCaptureResult(success)
    }

    // The manifest declares android.permission.CAMERA (needed so the implicit
    // ACTION_IMAGE_CAPTURE intent can actually resolve a camera app on some
    // OEM builds), which makes it a runtime-dangerous permission on API 23+.
    // Launching captureLauncher without ever requesting it crashed the
    // camera app on device-testing instead of showing the normal grant
    // dialog. pendingCaptureUri survives process death the same way
    // CaptureViewModel.onCaptureStarted's path does, since the permission
    // dialog -- like the camera app itself -- can cause this app to be
    // killed while it's in the background.
    var pendingCaptureUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var cameraPermissionDenied by rememberSaveable { mutableStateOf(false) }

    val cameraPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val uri = pendingCaptureUri
        if (granted && uri != null) {
            cameraPermissionDenied = false
            captureLauncher.launch(uri)
        } else {
            cameraPermissionDenied = true
            pendingCaptureUri = null
        }
    }

    fun startCapture() {
        val file = CaptureFileFactory.createCaptureFile(context)
        val uri = CaptureFileFactory.uriFor(context, file)
        viewModel.onCaptureStarted(file.absolutePath)

        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            cameraPermissionDenied = false
            captureLauncher.launch(uri)
        } else {
            pendingCaptureUri = uri
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    Column(modifier = Modifier.fillMaxSize().padding(16.dp)) {
        Text("Capture a document", style = MaterialTheme.typography.titleMedium)
        Text(
            "Works with no connection — captured documents are queued and shown below immediately.",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(bottom = 12.dp),
        )

        Button(
            modifier = Modifier.fillMaxWidth(),
            onClick = ::startCapture,
        ) {
            Text("Take photo")
        }

        if (cameraPermissionDenied) {
            Text(
                "Camera access is needed to capture a document. Grant it in Settings and try again.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(top = 8.dp),
            )
        }

        HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))

        Text("Queue (${queue.size})", style = MaterialTheme.typography.titleSmall)

        if (queue.isEmpty()) {
            // Stage 4's "empty states for 'no documents captured yet'" —
            // an empty LazyColumn alone reads as broken, not as "nothing
            // here yet, that's expected."
            Text(
                "No documents captured yet. Tap \"Take photo\" to capture your first one.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        }

        LazyColumn(modifier = Modifier.fillMaxWidth()) {
            items(queue, key = { it.localId }) { document ->
                QueueRow(document = document, onRetry = { viewModel.onRetry(document.localId) })
                HorizontalDivider()
            }
        }
    }
}

@Composable
private fun QueueRow(document: PendingDocument, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(document.localFilePath.substringAfterLast('/'), style = MaterialTheme.typography.bodyMedium)
        Text(
            text = statusLabel(document),
            style = MaterialTheme.typography.bodySmall,
            color = when (document.status) {
                PendingDocumentStatus.UPLOADED -> MaterialTheme.colorScheme.primary
                PendingDocumentStatus.FAILED -> MaterialTheme.colorScheme.error
                PendingDocumentStatus.QUEUED -> MaterialTheme.colorScheme.onSurfaceVariant
            },
        )
        if (document.status == PendingDocumentStatus.FAILED) {
            TextButton(onClick = onRetry) {
                Text("Retry")
            }
        }
    }
}

private fun statusLabel(document: PendingDocument): String = when (document.status) {
    PendingDocumentStatus.QUEUED -> "Queued — will upload when online"
    PendingDocumentStatus.UPLOADED -> "Uploaded"
    PendingDocumentStatus.FAILED -> "Failed: ${document.failureReason ?: "unknown reason"}"
}

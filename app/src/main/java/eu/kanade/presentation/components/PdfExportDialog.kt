package eu.kanade.presentation.components

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.util.storage.PdfExporter

@Composable
fun PdfExportDialog(
    defaultMergedName: String,
    isMultiBook: Boolean,
    onDismissRequest: () -> Unit,
    onConfirm: (mode: PdfExporter.ExportMode, mergedFileName: String, treeUri: Uri) -> Unit,
) {
    var selectedMode by remember { mutableStateOf(PdfExporter.ExportMode.MERGE_ALL) }
    var fileName by remember { mutableStateOf(defaultMergedName) }

    val folderPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri != null) {
            onConfirm(selectedMode, fileName.ifBlank { defaultMergedName }, uri)
        }
    }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        title = { Text(text = "Export as PDF") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Only downloaded chapters will be included.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selectedMode = PdfExporter.ExportMode.MERGE_ALL }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = selectedMode == PdfExporter.ExportMode.MERGE_ALL,
                        onClick = { selectedMode = PdfExporter.ExportMode.MERGE_ALL },
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (isMultiBook) {
                            "Merge all books & chapters into 1 PDF"
                        } else {
                            "Merge selected chapters into 1 PDF"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { selectedMode = PdfExporter.ExportMode.SEPARATE_FILES }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    RadioButton(
                        selected = selectedMode == PdfExporter.ExportMode.SEPARATE_FILES,
                        onClick = { selectedMode = PdfExporter.ExportMode.SEPARATE_FILES },
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = if (isMultiBook) {
                            "Separate PDF per book"
                        } else {
                            "Separate PDF per chapter"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }

                if (selectedMode == PdfExporter.ExportMode.MERGE_ALL) {
                    Spacer(modifier = Modifier.height(12.dp))
                    OutlinedTextField(
                        value = fileName,
                        onValueChange = { fileName = it },
                        label = { Text("PDF file name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { folderPicker.launch(null) }) {
                Text("Choose folder & export")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) {
                Text("Cancel")
            }
        },
    )
}

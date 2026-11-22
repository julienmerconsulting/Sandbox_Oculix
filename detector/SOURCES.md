# Sources of the test screenshots

Both images are screenshots of free software, published on Wikimedia Commons under the GNU General
Public License, attribution required. They are used unmodified as detector input.

| File | Source | Author |
|---|---|---|
| `images/CachyOS_welcome.png` | https://commons.wikimedia.org/wiki/File:CachyOS_2024.07.14_Desktop_Edition_welcome_-_English.png | CachyOS Team |
| `images/Clear_Linux_OS_GNOME_Desktop.png` | https://commons.wikimedia.org/wiki/File:Clear_Linux_OS_GNOME_Desktop.png | see the Commons page |

# Models

| Weights | Origin | Release of this repository |
|---|---|---|
| `model.onnx` | OmniParser `icon_detect` v3 (YOLOv9-E), exported to ONNX | `v3-onnx` |
| `omdet_turbo_image.onnx` and its manifest and tensors | `omlab/omdet-turbo-swin-tiny-hf`, image side exported to ONNX, text side frozen on five words | `omdet-onnx` |

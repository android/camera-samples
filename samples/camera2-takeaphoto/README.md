# Take a photo with Camera2

This sample shows a live camera preview, captures a JPEG and lets you review the image before saving it.

## Run the sample

1. Follow the [catalog setup instructions](../../README.md#how-to-run) and run the app on a device with a camera.
2. Open **Take a Photo** in the Camera2 section and grant camera access when prompted.
3. Tap the shutter to capture a photo. Review the image, then retake it or finish to save it.

## Follow the capture flow

- The [Compose screen](./src/main/java/com/android/camera2/takeaphoto/Camera2TakeAPhotoScreen.kt) connects the shutter button to `takePicture()` and displays the captured image.
- The [Camera2 controller](./src/main/java/com/android/camera2/takeaphoto/Camera2TakeAPhotoController.kt) configures a capture session with the preview and JPEG `ImageReader` surfaces.
- The [view model](./src/main/java/com/android/camera2/takeaphoto/Camera2TakeAPhotoViewModel.kt) processes the image. Retaking returns to the preview. Finishing calls `saveAndFinish()` to save the bitmap through `MediaStoreSaver`.

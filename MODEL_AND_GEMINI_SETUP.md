# SmartFridge2 model and Gemini setup

## Gemini API key

Add this line to the project's `local.properties` file (do not commit that file):

```properties
GEMINI_API_KEY=your_google_ai_studio_api_key
```

The app uses Gemini 2.5 Flash for full-frame product review. If the key is empty,
the request times out, or Gemini returns an error, the app falls back to on-device YOLO.

## Export the newly trained model

The uploaded `best.pt` is an Ultralytics PyTorch checkpoint. Android's current
TensorFlow Lite detector cannot load `.pt` directly.

In the same Windows Python virtual environment used for training:

```powershell
yolo export model=best.pt format=tflite imgsz=640
```

Copy the exported FLOAT32 TFLite model to:

```
app/src/main/assets/best_custom.tflite
```

Do not replace `best.tflite`: it remains the existing fallback model.

Important: the uploaded dataset is a packaged-goods dataset, not the top-down unpackaged-fruit/vegetable dataset planned for the fridge camera. This optional detector is kept separate and supplements the existing model; Gemini remains responsible for checking what is actually edible. The Colgate toothpaste and Safeguard soap classes are ignored by the food pipeline. Do not treat this model as a replacement for a future top-down produce model.

The new model's class order must match the uploaded `data.yaml`:

0. Coca Cola Can 250ml
1. Colgate 75g
2. Fanta 500ml
3. Lays Masala
4. Lipton Yellow Label Tea
5. Oreo Biscuit Half Roll
6. Safeguard Soap Bar

The app loads this model automatically only when `best_custom.tflite` exists.

The GitHub Actions build workflow uses the Android SDK 37.0 platform package.

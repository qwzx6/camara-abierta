![Nitid](branding/nitid-banner.png)

# Nitid

Aplicación de cámara de código abierto para teléfonos Android de gama baja (Android 8 o superior, pensada para equipos con 2 GB de RAM). Hace una ráfaga de fotos, elige el fotograma más nítido, guarda la original en la galería y crea en el propio teléfono una versión mejorada con procesado nativo en Rust e **inteligencia artificial local (LiteRT)**. Todo ocurre en el teléfono: sin internet, sin cuentas y sin recopilar datos.

## Funciones

### Cámara

- Vista previa a pantalla completa con CameraX.
- **Ráfaga de 3 a 6 fotos** según la memoria del teléfono; si la memoria libre es baja, la ráfaga se acorta y la app sigue funcionando.
- La captura, el guardado y el procesado se hacen en segundo plano: la vista previa sigue activa y la interfaz no se bloquea.
- Selección del **fotograma más nítido** de la ráfaga y guardado de la **original** en la galería (`Pictures/Nitid` en Android 8 y 9; álbum **Nitid** en Android 10 o superior).
- Flash (si el teléfono lo tiene) y cambio entre cámara trasera y delantera.
- **Zoom hasta 8x**: botones 1x, 2x, 4x y 8x, o pellizcando con dos dedos. Hasta el máximo que admite la cámara se usa su zoom; si el teléfono no llega a 8x, el resto se completa con **zoom digital**: la vista previa se amplía y la original guardada se recorta del centro con la misma orientación EXIF. La ráfaga y la mejora usan exactamente el mismo recorte.
- Avisos claros si se deniega el permiso de cámara o si la cámara no está disponible; la app no se cierra.

### Mejora de la foto: Rust + IA local (LiteRT)

La mejora tiene dos etapas que se ejecutan en segundo plano, en el propio teléfono:

1. **Rust** ([`rust/`](rust), crate `nitid_core`, compilado con `cargo-ndk` para `arm64-v8a` y `armeabi-v7a` y llamado por JNI):
   - **Alinear** cada fotograma de la ráfaga respecto al más nítido (pirámide de luminancia y precisión subpíxel).
   - **Promediar** los fotogramas alineados para quitar ruido.
   - **Balance de blancos** suave (tipo mundo gris, con ganancias limitadas y sin cambiar la exposición).
   - **Contraste local** moderado sobre la luminancia.
   - **Nitidez suave** con umbral para no realzar el ruido.
   - **Codificar** el JPEG conservando la orientación EXIF.
2. **IA local con LiteRT** (`com.google.ai.edge.litert:litert:1.4.2` y modelo incluido en el APK, sin descargas):
   - Modelo **Zero-DCE** en FP32 (DCE-Net de 7 capas, 336 KB, licencia Apache 2.0) ejecutado sobre una copia de 512×512 con el delegado CPU de LiteRT. Cabe y funciona en teléfonos de 2 GB sin GPU ni red.
   - La red estima una corrección de iluminación y tono. Nitid no sustituye la foto por la salida de 512 px: calcula un **mapa de cambio de tono**, lo adapta a la luminosidad media de la imagen (fuerza completa en fotos oscuras, mezcla moderada en fotos claras) y **protege las altas luces** para no quemar zonas ya brillantes. Después aplica ese mapa a la imagen de Rust a resolución completa, conservando el detalle y el suavizado de ruido.
   - El resultado es un cambio visible en fotos oscuras, normales y claras, no solo en escenas nocturnas.

- La **original y la mejorada se guardan como dos archivos distintos**: `IMG_aaaaMMdd_HHmmss.jpg` e `IMG_aaaaMMdd_HHmmss_nitid.jpg`. La original nunca se modifica ni se guarda haciéndola pasar por mejorada.
- Si el procesado en Rust o la IA fallan, la app lo muestra con un mensaje claro, indica que solo se guardó la original y **no crea ningún archivo de mejorada**.
- **Tiempos por paso**: la pantalla de resultado muestra cuánto tardó cada etapa (incluida la IA local), el total, la estimación de ruido y la luminosidad media antes/después.
- **Memoria y batería**: Rust usa un hilo menos que núcleos y LiteRT como máximo dos hilos. En equipos con poca memoria se reduce la resolución de trabajo o el número de fotogramas antes de rendirse; la IA trabaja con un lado mayor de hasta 2560 px. En teléfonos de 2 GB la mejorada queda en unos 3 MP; la original siempre se guarda a resolución completa.
- **Pruebas automáticas** en cada compilación:
  - `cargo test`: la salida difiere de la entrada, tiene menos ruido, la alineación recupera desplazamientos, el recorte de zoom cambia las dimensiones y un fallo no deja archivo de salida.
  - `scripts/verify_ai_model.py`: comprueba el SHA-256 del modelo, la forma de entrada/salida y que el algoritmo adaptativo produce un cambio visible y razonable en imágenes sintéticas oscuras, normales y claras sin quemar altas luces.
  - El APK final se inspecciona para verificar que incluye el modelo, LiteRT y las bibliotecas nativas.

### Ver la foto

- Pantalla de resultado con la foto, sus archivos guardados, el número de fotos de la ráfaga y el tiempo total.
- **Comparación antes/después** con los botones «Antes» y «Después» usando la misma vista: al cambiar de imagen se conservan exactamente el zoom y la posición.
- **Zoom táctil**: pellizcar para acercar o alejar, arrastrar con un dedo para recorrer la zona ampliada y doble toque para acercar o volver a la vista completa.
- La miniatura de la cámara reabre la última foto.

### Bienvenida y ajustes

- Bienvenida la primera vez, con los tres puntos de privacidad, la casilla «No volver a mostrar» y el botón «Empezar». Se puede volver a abrir desde Ajustes.
- Ajustes con acceso a la bienvenida, la información de privacidad y la versión.

## Privacidad

- **Sin internet**: la app no declara el permiso `INTERNET` ni ningún otro permiso de red. El modelo de IA viaja dentro del APK y la inferencia es local.
- **Sin cuentas ni telemetría**: no hay registro, inicio de sesión, analítica ni publicidad.
- **Solo en tu galería**: las fotos se guardan en el almacenamiento del teléfono y no salen de él.
- **Copias de seguridad desactivadas**: `allowBackup="false"`, así que las preferencias locales no se copian a la nube.
- **Permisos mínimos**: `CAMERA` y, solo en Android 8 y 9, `WRITE_EXTERNAL_STORAGE` para escribir en `Pictures/Nitid`. En Android 10 o superior no hace falta permiso de almacenamiento.
- **Comprobación del APK final**: en cada compilación se analiza el APK que se publica y la compilación falla si aparece `INTERNET` o cualquier permiso de red, aunque lo hubiera arrastrado una librería, o si faltan las bibliotecas nativas, LiteRT o el modelo de IA.

## Instalación

Requisitos: Android 8.0 o superior y una cámara trasera.

1. Abre la pestaña [Actions](../../actions) del repositorio, entra en la última ejecución correcta de **Android CI** y, en **Artifacts**, descarga `nitid-apk` y descomprímelo. Dentro está `nitid.apk`, firmado con la clave de publicación.
2. Instálalo de una de estas dos formas:
   - Con ADB: `adb install -r nitid.apk`
   - Sin cable: copia el APK al teléfono, ábrelo y acepta instalar apps de origen desconocido.
3. Al abrir la app por primera vez verás la bienvenida; pulsa «Empezar» y concede el permiso de cámara (en Android 8 y 9 también el de almacenamiento).

Notas:

- Si antes instalaste una compilación de depuración (debug) y ahora instalas la de publicación (o al contrario), desinstala primero la anterior: las firmas son distintas.
- Para compilar en local hacen falta JDK 17, el SDK y el NDK de Android, Rust con los destinos `aarch64-linux-android` y `armv7-linux-androideabi` y `cargo-ndk`:
  `cd rust && cargo ndk -t arm64-v8a -t armeabi-v7a -o ../app/src/main/jniLibs build --release`, y después `./gradlew assembleDebug` desde la raíz. Las pruebas del procesado se ejecutan con `cd rust && cargo test --release`; la del modelo, con `python scripts/verify_ai_model.py` (requiere `numpy`, `pillow` y `ai-edge-litert`).
- El modelo incluido está en `app/src/main/assets/models/zerodce_512.tflite`, con SHA-256 `5DF29EA762D9A287C80D83365D55F32B6435738F04DE1FEF2E17510990AE63D1`; su atribución y licencia están en `app/src/main/assets/models/NOTICE.txt`.
- El certificado de la firma de publicación tiene esta huella SHA-256: `5E:D0:9E:AB:19:B1:8C:A6:99:51:AC:A1:83:DC:CD:F4:79:71:B7:81:4C:B7:F8:6E:A6:DE:39:29:86:87:5E:E5`.

## Tecnologías

- **Kotlin** y **XML** con ViewBinding, sin Compose, para mantener el consumo de memoria bajo en teléfonos de 2 GB de RAM.
- **AndroidX**: AppCompat, Material Components, Activity, Core, ExifInterface y **CameraX 1.4.1** (core, camera2, lifecycle y view).
- **Rust** (`rust/`, crate `nitid_core`, edición 2021) con `jpeg-decoder`, `jpeg-encoder`, `rayon` y `jni`, compilado con `cargo-ndk` para `arm64-v8a` y `armeabi-v7a`.
- **LiteRT 1.4.2** con el modelo **Zero-DCE** (Apache 2.0) incluido en `app/src/main/assets/models/`.
- `minSdk` 26 (Android 8.0), `targetSdk` 35, JDK 17, Gradle 8.9 y Android Gradle Plugin 8.7.3.
- **Interfaz oscura y minimalista**: un solo color de acento (turquesa), iconos vectoriales de [Lucide](https://lucide.dev) y animaciones ligeras.
- **Marca**: el logo y la cabecera están en [`branding/`](branding). El icono de la app se genera a partir del logo como icono adaptativo (capa frontal, fondo y capa monocroma) con [`branding/make_icons.py`](branding/make_icons.py).
- **Compilación y publicación**: GitHub Actions ejecuta las pruebas de Rust y del modelo de IA, compila las bibliotecas nativas, compila el APK, comprueba sus permisos, su firma, sus bibliotecas nativas, el modelo y LiteRT, y lo sube como artifact. La clave de firma se guarda fuera del repositorio, en GitHub Secrets.

## Licencia

[Apache License 2.0](LICENSE).

Los iconos vectoriales de la interfaz provienen de [Lucide](https://lucide.dev) y se usan bajo su licencia ISC. El modelo Zero-DCE se usa bajo Apache License 2.0; consulta `app/src/main/assets/models/NOTICE.txt`.

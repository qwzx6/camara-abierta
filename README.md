![Nitid](branding/nitid-banner.png)

# Nitid

Aplicación de cámara de código abierto para teléfonos Android de gama baja (Android 8 o superior, pensada para equipos con 2 GB de RAM). Hace una ráfaga de fotos, elige el fotograma más nítido y lo guarda en la galería. Todo ocurre en el teléfono: sin internet, sin cuentas y sin recopilar datos.

## Funciones

### Cámara

- Vista previa a pantalla completa con CameraX.
- **Ráfaga de 3 a 6 fotos** según la memoria del teléfono; si la memoria libre es baja, la ráfaga se acorta y la app sigue funcionando.
- La captura y el guardado se hacen en segundo plano: la vista previa sigue activa y la interfaz no se bloquea.
- Selección del **fotograma más nítido** de la ráfaga y guardado en la galería (`Pictures/Nitid` en Android 8 y 9; álbum **Nitid** en Android 10 o superior).
- Flash (si el teléfono lo tiene) y cambio entre cámara trasera y delantera.
- **Zoom**: pellizcar con dos dedos sobre la vista previa o usar los botones 1x, 2x y 4x, siempre dentro del máximo que admite cada cámara. Los botones que superan el máximo del teléfono aparecen desactivados.
- Avisos claros si se deniega el permiso de cámara o si la cámara no está disponible; la app no se cierra.

### Ver la foto

- Pantalla de resultado con la foto guardada, su ubicación en la galería, el número de fotos de la ráfaga y el tiempo total.
- **Zoom táctil**: pellizcar para acercar o alejar, arrastrar con un dedo para recorrer la zona ampliada y doble toque para acercar o volver a la vista completa.
- La miniatura de la cámara reabre la última foto.

### Bienvenida y ajustes

- Bienvenida la primera vez, con los tres puntos de privacidad, la casilla «No volver a mostrar» y el botón «Empezar». Se puede volver a abrir desde Ajustes.
- Ajustes con acceso a la bienvenida, la información de privacidad y la versión.

### Próximamente

- Procesado de la ráfaga para mejorar la foto: alinear, promediar, ajustar el balance de blancos, realzar el contraste local y aplicar una nitidez suave.
- Mejora de fotos oscuras con inteligencia artificial local.
- Foto mejorada guardada junto a la original, con una comparación antes/después en la que ambas imágenes comparten el mismo zoom y la misma posición.

## Privacidad

- **Sin internet**: la app no declara el permiso `INTERNET` ni ningún otro permiso de red. No hay librerías de red entre sus dependencias.
- **Sin cuentas ni telemetría**: no hay registro, inicio de sesión, analítica ni publicidad.
- **Solo en tu galería**: las fotos se guardan en el almacenamiento del teléfono y no salen de él.
- **Copias de seguridad desactivadas**: `allowBackup="false"`, así que las preferencias locales no se copian a la nube.
- **Permisos mínimos**: `CAMERA` y, solo en Android 8 y 9, `WRITE_EXTERNAL_STORAGE` para escribir en `Pictures/Nitid`. En Android 10 o superior no hace falta permiso de almacenamiento.
- **Comprobación del APK final**: en cada compilación se analiza el APK que se publica y la compilación falla si aparece `INTERNET` o cualquier permiso de red, aunque lo hubiera arrastrado una librería.

## Instalación

Requisitos: Android 8.0 o superior y una cámara trasera.

1. Abre la pestaña [Actions](../../actions) del repositorio, entra en la última ejecución correcta de **Android CI** y, en **Artifacts**, descarga `nitid-apk` y descomprímelo. Dentro está `nitid.apk`, firmado con la clave de publicación.
2. Instálalo de una de estas dos formas:
   - Con ADB: `adb install -r nitid.apk`
   - Sin cable: copia el APK al teléfono, ábrelo y acepta instalar apps de origen desconocido.
3. Al abrir la app por primera vez verás la bienvenida; pulsa «Empezar» y concede el permiso de cámara (en Android 8 y 9 también el de almacenamiento).

Notas:

- Si antes instalaste una compilación de depuración (debug) y ahora instalas la de publicación (o al contrario), desinstala primero la anterior: las firmas son distintas.
- Para compilar en local hacen falta JDK 17 y el SDK de Android: `./gradlew assembleDebug`.
- El certificado de la firma de publicación tiene esta huella SHA-256: `CE:30:86:09:A2:B4:C7:41:93:28:8C:F6:EE:13:C0:B7:96:D1:C0:FF:CD:3F:1A:59:C6:BD:AB:71:9A:2D:59:15`.

## Tecnologías

- **Kotlin** y **XML** con ViewBinding, sin Compose, para mantener el consumo de memoria bajo en teléfonos de 2 GB de RAM.
- **AndroidX**: AppCompat, Material Components, Activity, Core y **CameraX 1.4.1** (core, camera2, lifecycle y view).
- `minSdk` 26 (Android 8.0), `targetSdk` 35, JDK 17, Gradle 8.9 y Android Gradle Plugin 8.7.3.
- **Interfaz oscura y minimalista**: un solo color de acento (turquesa), iconos vectoriales de [Lucide](https://lucide.dev) y animaciones ligeras.
- **Marca**: el logo y la cabecera están en [`branding/`](branding). El icono de la app se genera a partir del logo como icono adaptativo (capa frontal, fondo y capa monocroma) con [`branding/make_icons.py`](branding/make_icons.py).
- **Compilación y publicación**: GitHub Actions compila el APK, comprueba sus permisos y su firma y lo sube como artifact. La clave de firma se guarda fuera del repositorio, en GitHub Secrets.
- **Próximamente**: procesado de imagen nativo en **Rust** (cargo-ndk, `arm64-v8a` y `armeabi-v7a`, unido a Kotlin por JNI) e inferencia de **IA local con LiteRT** para fotos oscuras.

## Licencia

[Apache License 2.0](LICENSE).

Los iconos vectoriales de la interfaz provienen de [Lucide](https://lucide.dev) y se usan bajo su licencia ISC.

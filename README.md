# 🧩 Mincarpatch

Parches de [Morphe](https://morphe.software) para **Carmin** (`com.min.car`).

## ❓ Acerca de

Redirige la caché de documentos (PDF, SVG, SVGZ e imágenes) de Carmin hacia `/sdcard/Download/Carmin` para conservar y acceder fácilmente a los archivos descargados.

### Cómo usar estos parches

Haz clic en el botón de abajo o agrega manualmente la URL del repositorio en Morphe Manager: `https://github.com/viktormax3/Mincarpatch`

<a href="https://morphe.software/add-source?github=viktormax3/Mincarpatch">
  <img src=".github/assets/add-to-morphe.svg" alt="Add to Morphe" height="48">
</a>

> **Nota para Android 11+:** Al abrir un documento en Carmin parchado por primera vez, la app te pedirá habilitar **"Acceso a todos los archivos"** para poder escribir en `Download/Carmin`.

## 🩹 Lista de parches

<!-- PATCHES_START -->

#### La lista de parches se actualizará automáticamente tras el primer release.

<!-- PATCHES_END -->

### 🛠️ Compilar localmente

```bash
./gradlew :patches:buildAndroid
```

El archivo `.mpp` compilado se genera en `patches/build/libs/patches-*.mpp`.

## 📜 Licencia

Mincarpatch está bajo la licencia [GNU General Public License v3.0](LICENSE).

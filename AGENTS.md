# Fork changes

Minimize conflicts with upstream mpv-android. Prefer separate files for fork features and keep hooks in upstream files small.

Wrap fork changes in existing files with `mpv-android-changes::begin` and `mpv-android-changes::end` comments. Mark files owned entirely by this fork with `mpv-android-changes::file` at the beginning instead.

Use the file's comment syntax (`//` for Kotlin/C++/GLSL, `#` for shell/YAML, `<!-- -->` for XML). Keep required headers such as shebangs and XML declarations first. Keep markers accurate when moving or removing code.

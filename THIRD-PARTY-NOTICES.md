# Third-party notices

BambuFarm is based on [TFyre/bambu-farm](https://github.com/TFyre/bambu-farm) and is licensed under the [Apache License 2.0](LICENSE.txt). These parts by others are included in this repository and in the app. The license texts are in `bambu/src/main/resources/META-INF/licenses/`, which is `META-INF/licenses/` inside `bambu-web.jar`.

| Part | Where | License | Copyright |
|---|---|---|---|
| [hls.js](https://github.com/video-dev/hls.js/tree/v1.6.2) 1.6.2 | `META-INF/resources/hls.min.js` | Apache 2.0, `hls.js-LICENSE.txt` | 2017 Dailymotion, 2013-2015 Brightcove |
| [Barlow Condensed](https://github.com/jpt/barlow) 1.408 | Inside `etsystudio/thumbnail_creator.html` | SIL Open Font License 1.1, `BarlowCondensed-OFL.txt` | 2017 The Barlow Project Authors |
| [Source Sans 3](https://github.com/adobe-fonts/source-sans) 3.052 | Inside `etsystudio/thumbnail_creator.html` | SIL Open Font License 1.1, `SourceSans3-OFL.txt` | 2010-2024 Adobe, with Reserved Font Name 'Source' |
| Printer status icons from [OrcaSlicer](https://github.com/SoftFever/OrcaSlicer/tree/main/resources/images) | `META-INF/resources/bambu/*.svg` | GNU AGPL 3.0, `OrcaSlicer-AGPL-3.0.txt` | The OrcaSlicer and Bambu Studio authors |

The two fonts are the Latin subsets from [Fontsource](https://fontsource.org/).

The app also uses Java libraries, among them Quarkus, Vaadin, Bouncy Castle and Eclipse Paho. Maven downloads them when it builds, and they keep their own license files inside the finished app.

The Windows installer brings FFmpeg, OpenJDK and mediamtx along as separate programs. Their versions, licenses and source are in [installer/licenses/README.txt](installer/licenses/README.txt).

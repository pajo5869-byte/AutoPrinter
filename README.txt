AutoPrinter (Fabric, Minecraft 1.21.11) - untested source
WARNING: DonutSMP bans macros/auto-place. Using this there risks a ban.

Build
1. Install JDK 21 and Gradle 9.5.0.
2. Put the 1.21.11 Litematica and MaLiLib jars in libs/.
3. Run: gradle build
4. Copy build/libs/autoprinter-1.0.0.jar to your mods folder, with Fabric API, Litematica and MaLiLib.

Use
Load and place a schematic, stand next to it, then:
  /printer maxprice 500     (most you'll pay per item)
  /printer budget 100000    (most you'll spend in total)
  /printer start
  /printer stop

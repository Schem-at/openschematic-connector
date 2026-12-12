plugins {
    id("dev.kikugie.stonecutter")
}

stonecutter active "1.21.11"

val buildableVersions = listOf("1.21.8", "1.21.9", "1.21.10", "1.21.11", "26.1", "26.2", "26.3")

tasks.register("buildAllVersions") {
    group = "build"
    description = "Builds and collects the Fabric jar for every supported Minecraft version."
    buildableVersions.forEach { dependsOn(":fabric:$it:buildAndCollect") }
}

val activeVersion: String = (stonecutter.current ?: stonecutter.vcsVersion).project
listOf("runClient" to "client", "runServer" to "server").forEach { (taskName, kind) ->
    tasks.register(taskName) {
        group = "fabric"
        description = "Runs the active Minecraft version's $kind ($activeVersion)."
        dependsOn(":fabric:$activeVersion:$taskName")
    }
}

stonecutter parameters {
    replacements {
        // Mojang mappings renamed ResourceLocation -> Identifier in 1.21.11.
        string(current.parsed >= "1.21.11") {
            replace("ResourceLocation", "Identifier")
        }
        // 26.3 moved render backend out of blaze3d into com.mojang.renderpearl and swapped GLFW for SDL3.
        string(current.parsed >= "26.3") {
            replace("com.mojang.blaze3d.opengl.GlTexture", "com.mojang.renderpearl.backend.opengl.GlTexture")
            replace("com.mojang.blaze3d.textures.GpuTexture", "com.mojang.renderpearl.api.textures.GpuTexture")
            replace("InputConstants.Type.KEYSYM", "InputConstants.Type.KEYBOARD")
        }
    }
}

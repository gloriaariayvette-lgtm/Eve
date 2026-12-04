package com.vintos.eve.rayneo

import android.content.res.AssetManager
import android.graphics.BitmapFactory
import android.opengl.GLES30 as GL
import android.opengl.GLUtils
import android.opengl.Matrix
import android.util.Log
import io.github.alexskuznetsov.xrspatial.EyeFrame
import io.github.alexskuznetsov.xrspatial.PoseSample
import io.github.alexskuznetsov.xrspatial.XrRenderer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.atan2
import kotlin.math.hypot

/**
 * Draws him as a layered-image figure: the two turnaround stills nearest to where the wearer
 * stands around the floor anchor, each scaled to 1.8 m and stood on the same floor point,
 * cross-faded by angle. No mesh, no rig, no splat. The quad always turns to face the wearer.
 *
 * The glasses' display is additive (black shows as clear), so the two premultiplied stills are
 * summed with weights (1 - w) and w, which is exactly a cross-fade of the two images.
 */
internal class TurnaroundRenderer(
    private val assets: AssetManager,
    private val views: List<TurnView>,
    private val status: (String) -> Unit,
) : XrRenderer {
    private data class Anchor(val x: Float, val y: Float, val z: Float, val facing: Float)
    private val placement = AtomicReference<Float?>(null)
    private var anchor: Anchor? = null
    private var floor: Float? = null
    private var floorEyeHeight: Float? = null
    private var blend: Blend? = null
    private var textures = IntArray(0)
    private var program = 0
    private var buffer = 0
    private var mvpLocation = 0
    private var weightLocation = 0
    private val model = FloatArray(16)
    private val viewProjection = FloatArray(16)
    private val mvp = FloatArray(16)

    fun place(eyeHeight: Float) { placement.set(eyeHeight) }

    override fun onGlReady() {
        program = link()
        mvpLocation = GL.glGetUniformLocation(program, "mvp")
        weightLocation = GL.glGetUniformLocation(program, "weight")
        val vertices = floatArrayOf(-.5f,-.5f,0f,1f, .5f,-.5f,1f,1f, -.5f,.5f,0f,0f, .5f,.5f,1f,0f)
        val data = ByteBuffer.allocateDirect(vertices.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        data.put(vertices).flip()
        val ids = IntArray(1)
        GL.glGenBuffers(1, ids, 0)
        buffer = ids[0]
        GL.glBindBuffer(GL.GL_ARRAY_BUFFER, buffer)
        GL.glBufferData(GL.GL_ARRAY_BUFFER, vertices.size * 4, data, GL.GL_STATIC_DRAW)
        GL.glBindBuffer(GL.GL_ARRAY_BUFFER, 0)
        textures = IntArray(views.size)
        GL.glGenTextures(views.size, textures, 0)
        views.forEachIndexed { i, view ->
            val bitmap = try {
                assets.open("turnaround/${view.file}").use { BitmapFactory.decodeStream(it) }
            } catch (error: Exception) {
                Log.e("EveTurnaround", "Could not open ${view.file}", error); null
            }
            GL.glBindTexture(GL.GL_TEXTURE_2D, textures[i])
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MIN_FILTER, GL.GL_LINEAR_MIPMAP_LINEAR)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_MAG_FILTER, GL.GL_LINEAR)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_S, GL.GL_CLAMP_TO_EDGE)
            GL.glTexParameteri(GL.GL_TEXTURE_2D, GL.GL_TEXTURE_WRAP_T, GL.GL_CLAMP_TO_EDGE)
            if (bitmap != null) {
                GLUtils.texImage2D(GL.GL_TEXTURE_2D, 0, bitmap, 0) // decoded premultiplied
                GL.glGenerateMipmap(GL.GL_TEXTURE_2D)
                bitmap.recycle()
            } else {
                status("STILL DID NOT LOAD")
            }
        }
        GL.glBindTexture(GL.GL_TEXTURE_2D, 0)
    }

    override fun onDrawEye(eye: EyeFrame) {
        if (eye.eye == 0) update(eye.head)
        val fixed = anchor ?: return
        val pick = blend ?: return
        val yaw = degrees(atan2(eye.head.px - fixed.x, eye.head.pz - fixed.z))
        Matrix.multiplyMM(viewProjection, 0, eye.projection, 0, eye.view, 0)
        GL.glUseProgram(program)
        GL.glEnable(GL.GL_BLEND)
        GL.glBlendFunc(GL.GL_ONE, GL.GL_ONE)
        GL.glBindBuffer(GL.GL_ARRAY_BUFFER, buffer)
        GL.glEnableVertexAttribArray(0)
        GL.glEnableVertexAttribArray(1)
        GL.glVertexAttribPointer(0, 2, GL.GL_FLOAT, false, 16, 0)
        GL.glVertexAttribPointer(1, 2, GL.GL_FLOAT, false, 16, 8)
        GL.glActiveTexture(GL.GL_TEXTURE0)
        drawStill(pick.a, 1f - pick.weightB, fixed, yaw)
        drawStill(pick.b, pick.weightB, fixed, yaw)
        GL.glDisableVertexAttribArray(0)
        GL.glDisableVertexAttribArray(1)
        GL.glBindBuffer(GL.GL_ARRAY_BUFFER, 0)
        GL.glBindTexture(GL.GL_TEXTURE_2D, 0)
        GL.glDisable(GL.GL_BLEND)
        GL.glUseProgram(0)
    }

    private fun drawStill(index: Int, weight: Float, fixed: Anchor, yaw: Float) {
        if (weight < .002f) return
        val view = views[index]
        Matrix.setIdentityM(model, 0)
        Matrix.translateM(model, 0, fixed.x, fixed.y, fixed.z)
        Matrix.rotateM(model, 0, yaw, 0f, 1f, 0f)
        Matrix.translateM(model, 0, view.centerX, view.centerY, 0f)
        Matrix.scaleM(model, 0, view.width, view.height, 1f)
        Matrix.multiplyMM(mvp, 0, viewProjection, 0, model, 0)
        GL.glUniformMatrix4fv(mvpLocation, 1, false, mvp, 0)
        GL.glUniform1f(weightLocation, weight)
        GL.glBindTexture(GL.GL_TEXTURE_2D, textures[index])
        GL.glDrawArrays(GL.GL_TRIANGLE_STRIP, 0, 4)
    }

    private fun update(head: PoseSample) {
        placement.getAndSet(null)?.let { eyeHeight ->
            val qx = head.qx; val qy = head.qy; val qz = head.qz; val qw = head.qw
            val x = -2f * (qx * qz + qw * qy)
            val y = -2f * (qy * qz - qw * qx)
            val z = -1f + 2f * (qx * qx + qy * qy)
            val ground = if (floorEyeHeight == eyeHeight) floor!! else head.py - eyeHeight
            val distance = if (y < -.10f) (ground - head.py) / y else -1f
            if (distance in .5f..8f && hypot(x, z) > .1f) {
                floor = ground
                floorEyeHeight = eyeHeight
                anchor = Anchor(head.px + x * distance, ground, head.pz + z * distance, degrees(atan2(-x, -z)))
                status("")
            } else {
                status("LOOK AT FLOOR AND TAP")
            }
        }
        val fixed = anchor ?: return
        val bearing = degrees(atan2(head.px - fixed.x, head.pz - fixed.z)) - fixed.facing
        blend = TurnaroundBlend.pick(views, bearing)
    }

    override fun onGlRelease() {
        if (textures.isNotEmpty()) GL.glDeleteTextures(textures.size, textures, 0)
        textures = IntArray(0)
        blend = null
        anchor = null
        floor = null
        floorEyeHeight = null
        placement.set(null)
        if (buffer != 0) GL.glDeleteBuffers(1, intArrayOf(buffer), 0)
        if (program != 0) GL.glDeleteProgram(program)
        buffer = 0
        program = 0
    }

    private fun link(): Int {
        fun compile(type: Int, source: String): Int {
            val shader = GL.glCreateShader(type)
            GL.glShaderSource(shader, source)
            GL.glCompileShader(shader)
            val ok = IntArray(1)
            GL.glGetShaderiv(shader, GL.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { GL.glGetShaderInfoLog(shader) }
            return shader
        }
        val vertex = compile(GL.GL_VERTEX_SHADER, VERTEX)
        val fragment = compile(GL.GL_FRAGMENT_SHADER, FRAGMENT)
        val result = GL.glCreateProgram()
        GL.glAttachShader(result, vertex)
        GL.glAttachShader(result, fragment)
        GL.glLinkProgram(result)
        GL.glDeleteShader(vertex)
        GL.glDeleteShader(fragment)
        val ok = IntArray(1)
        GL.glGetProgramiv(result, GL.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { GL.glGetProgramInfoLog(result) }
        return result
    }

    private fun degrees(radians: Float) = radians * (180f / Math.PI.toFloat())

    private companion object {
        const val VERTEX = """#version 300 es
layout(location=0) in vec2 position;
layout(location=1) in vec2 uv;
uniform mat4 mvp;
out vec2 stillUV;
void main() {
    gl_Position = mvp * vec4(position, 0.0, 1.0);
    stillUV = uv;
}
"""
        const val FRAGMENT = """#version 300 es
precision mediump float;
uniform sampler2D still;
uniform float weight;
in vec2 stillUV;
out vec4 outColor;
void main() {
    vec4 c = texture(still, stillUV); // premultiplied: black where he isn't
    outColor = vec4(c.rgb * weight, 1.0);
}
"""
    }
}

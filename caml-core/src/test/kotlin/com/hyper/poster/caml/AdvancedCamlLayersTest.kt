package com.hyper.poster.caml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class AdvancedCamlLayersTest {

    @Test
    fun parsesGradientShapeEmitterReplicatorFiltersAndParallax() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <caml xmlns="http://www.apple.com/CoreAnimation/1.0">
              <CALayer id="root" name="Root Layer" bounds="0 0 390 844" position="195 422">
                <style>
                  <wallpaperParallaxGroups type="NSArray">
                    <NSDictionary targetId="grad1" keyPath="position.x" axis="roll" minValue="-20" maxValue="20"/>
                  </wallpaperParallaxGroups>
                </style>
                <sublayers>
                  <CAGradientLayer id="grad1" name="Sky" bounds="0 0 390 844" position="195 422" type="axial" startPoint="0.5 0" endPoint="0.5 1" transform.rotation.x="0.2" sublayerTransform="perspective(800)">
                    <colors>
                      <CGColor value="0.1 0.2 0.8" opacity="1"/>
                      <CGColor value="0.9 0.4 0.2" opacity="1"/>
                    </colors>
                    <locations>
                      <real value="0"/>
                      <real value="1"/>
                    </locations>
                    <filters>
                      <CAFilter filter="gaussianBlur" name="blur" inputRadius="12"/>
                      <CAFilter filter="colorSaturate" name="sat" inputAmount="1.35"/>
                    </filters>
                  </CAGradientLayer>
                  <CAShapeLayer id="shape1" name="Ring" bounds="0 0 200 200" position="195 422" path="M 0 100 L 200 100 Z" lineWidth="4" strokeStart="0" strokeEnd="0.75">
                    <strokeColor value="1 1 1" opacity="0.9"/>
                  </CAShapeLayer>
                  <CAEmitterLayer id="emit1" name="Snow" bounds="0 0 390 844" position="195 422" emitterPosition="195 844" emitterSize="390 10" emitterShape="line" birthRate="1">
                    <emitterCells>
                      <CAEmitterCell name="flake" birthRate="18" lifetime="4" velocity="60" velocityRange="20" emissionLongitude="-1.57" emissionRange="0.3" scale="0.4" alphaSpeed="-0.2">
                        <color value="1 1 1" opacity="0.85"/>
                      </CAEmitterCell>
                    </emitterCells>
                  </CAEmitterLayer>
                  <CAReplicatorLayer id="rep1" name="Orbit" bounds="0 0 100 100" position="195 422" instanceCount="6" instanceTransform="rotate(60deg)" instanceAlphaOffset="-0.1"/>
                </sublayers>
              </CALayer>
            </caml>
        """.trimIndent()

        val pkg = CamlParser.parse(xml.toByteArray(), File("."), "advanced_test")
        assertTrue(pkg.hasVisualContent)
        assertTrue(pkg.hasContinuousAnimations)

        val grad = pkg.allLayerIds["grad1"]!!
        assertNotNull(grad.gradient)
        assertEquals(2, grad.gradient!!.colors.size)
        assertEquals(2, grad.filters.size)
        assertEquals(12f, grad.filters[0].inputRadius, 0.01f)
        assertEquals(-1f / 800f, grad.perspectiveM34, 0.0001f)

        val shape = pkg.allLayerIds["shape1"]!!
        assertNotNull(shape.shape)
        assertEquals("M 0 100 L 200 100 Z", shape.shape!!.pathData)
        assertEquals(0.75f, shape.shape!!.strokeEnd, 0.01f)

        val emit = pkg.allLayerIds["emit1"]!!
        assertNotNull(emit.emitter)
        assertEquals(1, emit.emitter!!.cells.size)
        assertEquals(18f, emit.emitter!!.cells[0].birthRate, 0.01f)

        val rep = pkg.allLayerIds["rep1"]!!
        assertNotNull(rep.replicator)
        assertEquals(6, rep.replicator!!.instanceCount)

        // Verify gyroscope parallax modulates position.x smoothly
        val rt = CaPackageRuntime(pkg)
        rt.setState(PosterState.LOCKED, PosterAppearance.DARK, immediate = true)
        rt.setGyroTilt(pitchNormalized = 0f, rollNormalized = 1f)
        assertEquals(215f, rt.property(grad, "position.x", grad.positionX), 0.1f)
        rt.setGyroTilt(pitchNormalized = 0f, rollNormalized = -1f)
        assertEquals(175f, rt.property(grad, "position.x", grad.positionX), 0.1f)
    }

    @Test
    fun parsesHueRotateFilterChildGradientTypeAndLayerMask() {
        val xml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <caml xmlns="http://www.apple.com/CoreAnimation/1.0">
              <CALayer id="root" name="Root Layer" bounds="0 0 390 844" position="195 422">
                <sublayers>
                  <CAGradientLayer id="rad" name="RadialBg" bounds="0 0 390 844" position="195 422">
                    <colors>
                      <CGColor value="1 0.8 0.5" opacity="1"/>
                      <CGColor value="0 0 0" opacity="1"/>
                    </colors>
                    <type value="radial"/>
                    <filters>
                      <CAFilter filter="colorHueRotate" name="Hue" enabled="true" inputAngle="1.5708"/>
                    </filters>
                    <mask>
                      <CAGradientLayer id="rad_mask" name="SweepMask" bounds="0 0 390 844" position="195 422" type="axial" startPoint="0.5 0" endPoint="0.5 1">
                        <colors>
                          <CGColor value="1 1 1" opacity="0"/>
                          <CGColor value="1 1 1" opacity="1"/>
                        </colors>
                      </CAGradientLayer>
                    </mask>
                  </CAGradientLayer>
                </sublayers>
                <states>
                  <LKState name="Sleep">
                    <elements>
                      <LKStateSetValue targetId="rad_mask" keyPath="position.y"><value type="real" value="-200"/></LKStateSetValue>
                    </elements>
                  </LKState>
                  <LKState name="Locked">
                    <elements>
                      <LKStateSetValue targetId="rad_mask" keyPath="position.y"><value type="real" value="422"/></LKStateSetValue>
                    </elements>
                  </LKState>
                </states>
              </CALayer>
            </caml>
        """.trimIndent()

        val pkg = CamlParser.parse(xml.toByteArray(), File("."), "mask_hue_test")
        val rad = pkg.allLayerIds["rad"]!!
        assertEquals("radial", rad.gradient!!.type)
        assertEquals(1.5708f, rad.filters.first().inputAngle, 0.001f)
        assertNotNull(rad.maskLayer)
        assertEquals("rad_mask", rad.maskLayer!!.id)

        val rt = CaPackageRuntime(pkg)
        rt.setState(PosterState.SLEEP, PosterAppearance.DARK, immediate = true)
        assertEquals(-200f, rt.property(rad.maskLayer!!, "position.y", rad.maskLayer!!.positionY), 0.1f)
        rt.setState(PosterState.LOCKED, PosterAppearance.DARK, immediate = true)
        assertEquals(422f, rt.property(rad.maskLayer!!, "position.y", rad.maskLayer!!.positionY), 0.1f)
    }
}

// The panorama viewer (truly_panorama, 2026-12-16): each pixel of the view
// is a ray from the middle of a sphere; the ray's longitude and latitude
// pick the colour from the equirectangular picture. A partial panorama is
// the cropped part of the full sphere (GPano), drawn in place, dark grey
// outside it.
#version 460 core

#include <flutter/runtime_effect.glsl>

// The view's size in logical pixels.
uniform vec2 uSize;
// Where the view looks: yaw (radians, 0 the picture's middle, positive to
// the right) and pitch (positive up).
uniform float uYaw;
uniform float uPitch;
// tan of half the field of view across the view's shorter side.
uniform float uTanHalf;
// The picture's place in the full sphere, as fractions of its width and
// height: left, top, width, height.
uniform vec4 uCrop;
// 1 when the picture goes the whole way round (wraps at its edges).
uniform float uWraps;
// How far the view is turned round where it looks (radians, positive
// anticlockwise on the screen): 0 for the viewer, the phone's own roll for
// the capture screen's overlay (2026-12-16), which lines the sphere so far
// up with the live camera. A see-through picture stays see-through.
uniform float uRoll;

uniform sampler2D uTex;

out vec4 fragColor;

const float PI = 3.14159265358979;

void main() {
  vec2 p = FlutterFragCoord().xy;
  float half_short = min(uSize.x, uSize.y) * 0.5;
  // Screen to the view's plane: x right, y up.
  float sx = (p.x - uSize.x * 0.5) / half_short * uTanHalf;
  float sy0 = -(p.y - uSize.y * 0.5) / half_short * uTanHalf;
  // Turned by the roll: the screen's axes as the view's unrolled ones.
  float cr = cos(uRoll);
  float sr = sin(uRoll);
  float sx0 = sx;
  sx = cr * sx0 - sr * sy0;
  float sy = sr * sx0 + cr * sy0;

  // The view's axes: x east-ish, y up, z ahead at yaw 0.
  float cy = cos(uYaw);
  float sy_ = sin(uYaw);
  float cp = cos(uPitch);
  float sp = sin(uPitch);
  vec3 forward = vec3(cp * sy_, sp, cp * cy);
  vec3 right = vec3(cy, 0.0, -sy_);
  vec3 up = vec3(-sp * sy_, cp, -sp * cy);
  vec3 d = normalize(forward + right * sx + up * sy);

  float lon = atan(d.x, d.z);              // -PI..PI, 0 ahead
  float lat = asin(clamp(d.y, -1.0, 1.0)); // -PI/2..PI/2
  float u = (lon + PI) / (2.0 * PI);
  float v = (PI * 0.5 - lat) / PI;

  float tu = (u - uCrop.x) / uCrop.z;
  float tv = (v - uCrop.y) / uCrop.w;
  if (uWraps > 0.5) {
    tu = fract(tu);
  }
  if (tu < 0.0 || tu > 1.0 || tv < 0.0 || tv > 1.0) {
    fragColor = vec4(0.13, 0.13, 0.13, 1.0);
    return;
  }
  fragColor = texture(uTex, vec2(tu, tv));
}

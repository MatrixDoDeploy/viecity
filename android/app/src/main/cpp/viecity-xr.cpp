// SPDX-License-Identifier: LicenseRef-AGPL-3.0-only-OpenSSL
//
// VIE City VR: OpenXR layer for the Quest.
// Shows the Remote Play stream on a curved screen and delivers
// head, hands and buttons of the Touch controllers to the Kotlin side.
// The video goes straight into an Android surface swapchain,
// so the decoder writes directly onto the screen.

#include <jni.h>
#include <android/log.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <GLES2/gl2ext.h>   // GL_TEXTURE_EXTERNAL_OES

#define XR_USE_PLATFORM_ANDROID
#define XR_USE_GRAPHICS_API_OPENGL_ES
#include <openxr/openxr.h>
#include <openxr/openxr_platform.h>

#include <atomic>
#include <chrono>
#include <cmath>
#include <cstring>
#include <mutex>
#include <thread>
#include <vector>

#define LOG_TAG "VieCityXR"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

// Layout of the array that goes to Kotlin each frame. Must match XrFrame.kt.
enum {
	F_HEAD_QUAT = 0,   // x y z w
	F_HEAD_POS = 4,    // x y z
	F_RIGHT_QUAT = 7,
	F_RIGHT_POS = 11,
	F_LEFT_QUAT = 14,
	F_LEFT_POS = 18,
	F_LX = 21, F_LY, F_RX, F_RY,
	F_LTRIG, F_RTRIG, F_LGRIP, F_RGRIP,
	F_BUTTONS,
	F_VALID,
	F_COUNT
};

enum {
	BTN_A = 1, BTN_B = 2, BTN_X = 4, BTN_Y = 8,
	BTN_LSTICK = 16, BTN_RSTICK = 32, BTN_MENU = 64
};

enum { VALID_HEAD = 1, VALID_RIGHT = 2, VALID_LEFT = 4 };

// Default size of the video surface. The real size comes from the stream profile.
const int kDefaultVideoWidth = 1920;
const int kDefaultVideoHeight = 1080;

// Surroundings around the screen
// GLOW shows the game itself again, enlarged and dimmed behind the screen, so its colours
// fill the view instead of black.
enum { ENV_DARK = 0, ENV_SKYLINE = 1, ENV_ROOM = 2, ENV_GLOW = 3, ENV_IMMERSIVE = 4 };

// Full immersion: a larger, slightly taller screen whose centre keeps the game's proportions
// while the edges are drawn together a little (tanh), and a glow that fills the rest of the view.
// Kept moderate so the corners (minimap and health bottom left, wanted level top right)
// stay inside the view and are only lightly compressed, still easy to read.
const float kImmersiveAngle = 1.08f;    // screen width relative to the size setting
const float kImmersiveTaller = 1.0f;    // screen height gain over 16:9
const float kImmersiveWarpX = 0.25f;    // edge compression, horizontal and vertical
const float kImmersiveWarpY = 0.15f;
const float kImmersiveGlowY = 3.5f;     // the glow reaches far above and below the screen
const float kImmersiveGlowFloor = 0.5f; // the glow never fades below half its strength

// Where the overlay panel (help, menu, messages) hangs, relative to the screen
enum { OVERLAY_BELOW = 0, OVERLAY_CENTER = 1 };

struct Screen {
	std::atomic<float> radius{2.0f};       // distance from the eyes to the middle of the screen, meters
	std::atomic<float> angle{1.66f};       // how wide the screen looks, radians (about 95 degrees)
	// 0 = flat, 1 = bent around the head. In between the screen is part of a larger circle
	// whose centre lies behind the head, so it curves gently and the edges do not bend away.
	std::atomic<float> curve{0.45f};
	std::atomic<float> height{0.0f};       // height of the center relative to the head
	// Screen follows the head. With the head camera the picture stays in front of the eyes this way,
	// instead of looking out past the edge of the screen.
	std::atomic<bool> follow{true};
	std::atomic<float> followTau{0.18f};   // seconds, smaller = tighter
	// Surroundings: dark room, skyline panorama or the real room (passthrough)
	std::atomic<int> environment{ENV_DARK};
	// Brightness of the skyline, or how visible the real room is, 0 to 1
	std::atomic<float> ambient{0.0f};
	// Pose in LOCAL space, used only by the XR thread
	float yaw = 0.0f, pitch = 0.0f;
	float pos[3] = {0.0f, 0.0f, 0.0f};
	XrTime lastTime = 0;
};

struct Haptic {
	std::atomic<float> amplitude[2] = {{0.0f}, {0.0f}};
	std::atomic<int> durationMs[2] = {{0}, {0}};
	std::atomic<bool> pending[2] = {{false}, {false}};
};

struct App {
	JavaVM *vm = nullptr;
	jobject activity = nullptr;   // global reference
	jmethodID onFrame = nullptr;
	jmethodID onSurface = nullptr;
	jmethodID onExit = nullptr;

	std::thread thread;
	std::atomic<bool> stopRequested{false};
	std::atomic<bool> recenterRequested{false};
	Screen screen;
	Haptic haptic;

	EGLDisplay eglDisplay = EGL_NO_DISPLAY;
	EGLConfig eglConfig = nullptr;
	EGLContext eglContext = EGL_NO_CONTEXT;
	EGLSurface eglSurface = EGL_NO_SURFACE;

	XrInstance instance = XR_NULL_HANDLE;
	XrSystemId systemId = XR_NULL_SYSTEM_ID;
	XrSession session = XR_NULL_HANDLE;
	XrSpace localSpace = XR_NULL_HANDLE;
	XrSpace viewSpace = XR_NULL_HANDLE;
	XrSwapchain videoSwapchain = XR_NULL_HANDLE;
	jobject videoSurface = nullptr;
	int videoWidth = kDefaultVideoWidth, videoHeight = kDefaultVideoHeight;
	// Size requested from Kotlin. The XR thread rebuilds the video surface when it differs.
	std::atomic<int> wantedVideoWidth{kDefaultVideoWidth}, wantedVideoHeight{kDefaultVideoHeight};
	bool sessionRunning = false;
	bool hasImageLayout = false, hasLayerSettings = false, hasColorScale = false, hasEquirect = false;
	bool hasPassthrough = false;
	bool glowFailed = false;

	// Video through our own texture (SurfaceTexture + GL) instead of straight into an Android
	// surface swapchain. Needed for the glow, which continues the picture past the screen edge.
	std::atomic<bool> wantGl{false};
	bool usingGl = false;
	// Set by nativeSetVideoOutput: rebuild the video output even when nothing about it changed,
	// because Kotlin is waiting for onXrSurface.
	std::atomic<bool> rebuildVideo{false};
	struct {
		GLuint externalTex = 0;
		jobject surfaceTexture = nullptr;            // global reference
		jmethodID updateTexImage = nullptr, getTransformMatrix = nullptr, release = nullptr;
		jfloatArray matrixArray = nullptr;           // global reference
		float texMatrix[16] = {1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1};
		GLuint progScreen = 0, progDownExternal = 0, progDown = 0, progGlow = 0;
		GLuint vao = 0, fbo = 0;
		GLuint small[2] = {0, 0};
		int smallW[2] = {256, 32}, smallH[2] = {144, 18};
		XrSwapchain screenSwapchain = XR_NULL_HANDLE, glowSwapchain = XR_NULL_HANDLE;
		std::vector<XrSwapchainImageOpenGLESKHR> screenImages, glowImages;
		int glowW = 640, glowH = 360;
	} gl;

	// Surroundings: a panorama image (2:1), uploaded once and only displayed afterwards
	std::vector<uint8_t> envPixels;
	int envWidth = 0, envHeight = 0;
	XrSwapchain envSwapchain = XR_NULL_HANDLE;

	// Overlay panel: help, settings menu, messages. Kotlin draws it, the XR thread uploads it.
	std::mutex overlayLock;
	std::vector<uint8_t> overlayPending;   // guarded by overlayLock
	int overlayPendingWidth = 0, overlayPendingHeight = 0;
	bool overlayDirty = false;             // guarded by overlayLock
	std::atomic<bool> overlayVisible{false};
	std::atomic<int> overlayPlacement{OVERLAY_BELOW};
	std::atomic<float> overlayMeters{1.15f};   // width of the panel in the room
	XrSwapchain overlaySwapchain = XR_NULL_HANDLE;
	int overlayWidth = 0, overlayHeight = 0;

	// Passthrough (XR_FB_passthrough): the real room around the screen
	XrPassthroughFB passthrough = XR_NULL_HANDLE;
	XrPassthroughLayerFB passthroughLayer = XR_NULL_HANDLE;
	bool passthroughRunning = false;
	float passthroughOpacity = -1.0f;
	PFN_xrCreatePassthroughFB createPassthrough = nullptr;
	PFN_xrDestroyPassthroughFB destroyPassthrough = nullptr;
	PFN_xrPassthroughStartFB passthroughStart = nullptr;
	PFN_xrPassthroughPauseFB passthroughPause = nullptr;
	PFN_xrCreatePassthroughLayerFB createPassthroughLayer = nullptr;
	PFN_xrDestroyPassthroughLayerFB destroyPassthroughLayer = nullptr;
	PFN_xrPassthroughLayerResumeFB passthroughLayerResume = nullptr;
	PFN_xrPassthroughLayerPauseFB passthroughLayerPause = nullptr;
	PFN_xrPassthroughLayerSetStyleFB passthroughLayerSetStyle = nullptr;

	XrActionSet actionSet = XR_NULL_HANDLE;
	XrPath handPath[2] = {XR_NULL_PATH, XR_NULL_PATH}; // 0 left, 1 right
	XrAction stick = XR_NULL_HANDLE, trigger = XR_NULL_HANDLE, grip = XR_NULL_HANDLE;
	XrAction stickClick = XR_NULL_HANDLE, aimPose = XR_NULL_HANDLE, vibrate = XR_NULL_HANDLE;
	XrAction btnA = XR_NULL_HANDLE, btnB = XR_NULL_HANDLE, btnX = XR_NULL_HANDLE, btnY = XR_NULL_HANDLE;
	XrAction btnMenu = XR_NULL_HANDLE;
	XrSpace aimSpace[2] = {XR_NULL_HANDLE, XR_NULL_HANDLE};
};

App *g_app = nullptr;
// Guards g_app. The setters below are called from the main thread, the XR thread and the
// stream session thread (rumble), while nativeStop deletes the App on the main thread.
// Without the lock a late rumble event could write into freed memory.
std::mutex g_appLock;

bool check(XrResult r, const char *what)
{
	if(XR_FAILED(r))
	{
		LOGE("%s failed: %d", what, (int)r);
		return false;
	}
	return true;
}

bool initEgl(App &app)
{
	app.eglDisplay = eglGetDisplay(EGL_DEFAULT_DISPLAY);
	if(app.eglDisplay == EGL_NO_DISPLAY || !eglInitialize(app.eglDisplay, nullptr, nullptr))
		return false;
	const EGLint configAttribs[] = {
		EGL_RENDERABLE_TYPE, EGL_OPENGL_ES3_BIT,
		EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
		EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
		EGL_NONE
	};
	EGLint count = 0;
	if(!eglChooseConfig(app.eglDisplay, configAttribs, &app.eglConfig, 1, &count) || count < 1)
		return false;
	const EGLint contextAttribs[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
	app.eglContext = eglCreateContext(app.eglDisplay, app.eglConfig, EGL_NO_CONTEXT, contextAttribs);
	if(app.eglContext == EGL_NO_CONTEXT)
		return false;
	const EGLint surfaceAttribs[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
	app.eglSurface = eglCreatePbufferSurface(app.eglDisplay, app.eglConfig, surfaceAttribs);
	if(app.eglSurface == EGL_NO_SURFACE)
		return false;
	return eglMakeCurrent(app.eglDisplay, app.eglSurface, app.eglSurface, app.eglContext) == EGL_TRUE;
}

void shutdownEgl(App &app)
{
	if(app.eglDisplay == EGL_NO_DISPLAY)
		return;
	eglMakeCurrent(app.eglDisplay, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
	if(app.eglSurface != EGL_NO_SURFACE)
		eglDestroySurface(app.eglDisplay, app.eglSurface);
	if(app.eglContext != EGL_NO_CONTEXT)
		eglDestroyContext(app.eglDisplay, app.eglContext);
	eglTerminate(app.eglDisplay);
	app.eglDisplay = EGL_NO_DISPLAY;
}

XrPath path(App &app, const char *s)
{
	XrPath p = XR_NULL_PATH;
	xrStringToPath(app.instance, s, &p);
	return p;
}

XrAction makeAction(App &app, XrActionType type, const char *name, bool bothHands)
{
	XrActionCreateInfo info = {XR_TYPE_ACTION_CREATE_INFO};
	info.actionType = type;
	strncpy(info.actionName, name, XR_MAX_ACTION_NAME_SIZE - 1);
	strncpy(info.localizedActionName, name, XR_MAX_LOCALIZED_ACTION_NAME_SIZE - 1);
	if(bothHands)
	{
		info.countSubactionPaths = 2;
		info.subactionPaths = app.handPath;
	}
	XrAction action = XR_NULL_HANDLE;
	check(xrCreateAction(app.actionSet, &info, &action), name);
	return action;
}

bool initActions(App &app)
{
	app.handPath[0] = path(app, "/user/hand/left");
	app.handPath[1] = path(app, "/user/hand/right");

	XrActionSetCreateInfo setInfo = {XR_TYPE_ACTION_SET_CREATE_INFO};
	strcpy(setInfo.actionSetName, "play");
	strcpy(setInfo.localizedActionSetName, "Play");
	if(!check(xrCreateActionSet(app.instance, &setInfo, &app.actionSet), "xrCreateActionSet"))
		return false;

	app.stick = makeAction(app, XR_ACTION_TYPE_VECTOR2F_INPUT, "stick", true);
	app.trigger = makeAction(app, XR_ACTION_TYPE_FLOAT_INPUT, "trigger", true);
	app.grip = makeAction(app, XR_ACTION_TYPE_FLOAT_INPUT, "grip", true);
	app.stickClick = makeAction(app, XR_ACTION_TYPE_BOOLEAN_INPUT, "stick_click", true);
	app.aimPose = makeAction(app, XR_ACTION_TYPE_POSE_INPUT, "aim", true);
	app.vibrate = makeAction(app, XR_ACTION_TYPE_VIBRATION_OUTPUT, "vibrate", true);
	app.btnA = makeAction(app, XR_ACTION_TYPE_BOOLEAN_INPUT, "a", false);
	app.btnB = makeAction(app, XR_ACTION_TYPE_BOOLEAN_INPUT, "b", false);
	app.btnX = makeAction(app, XR_ACTION_TYPE_BOOLEAN_INPUT, "x", false);
	app.btnY = makeAction(app, XR_ACTION_TYPE_BOOLEAN_INPUT, "y", false);
	app.btnMenu = makeAction(app, XR_ACTION_TYPE_BOOLEAN_INPUT, "menu", false);

	std::vector<XrActionSuggestedBinding> b = {
		{app.stick, path(app, "/user/hand/left/input/thumbstick")},
		{app.stick, path(app, "/user/hand/right/input/thumbstick")},
		{app.trigger, path(app, "/user/hand/left/input/trigger/value")},
		{app.trigger, path(app, "/user/hand/right/input/trigger/value")},
		{app.grip, path(app, "/user/hand/left/input/squeeze/value")},
		{app.grip, path(app, "/user/hand/right/input/squeeze/value")},
		{app.stickClick, path(app, "/user/hand/left/input/thumbstick/click")},
		{app.stickClick, path(app, "/user/hand/right/input/thumbstick/click")},
		{app.aimPose, path(app, "/user/hand/left/input/aim/pose")},
		{app.aimPose, path(app, "/user/hand/right/input/aim/pose")},
		{app.vibrate, path(app, "/user/hand/left/output/haptic")},
		{app.vibrate, path(app, "/user/hand/right/output/haptic")},
		{app.btnA, path(app, "/user/hand/right/input/a/click")},
		{app.btnB, path(app, "/user/hand/right/input/b/click")},
		{app.btnX, path(app, "/user/hand/left/input/x/click")},
		{app.btnY, path(app, "/user/hand/left/input/y/click")},
		{app.btnMenu, path(app, "/user/hand/left/input/menu/click")},
	};
	XrInteractionProfileSuggestedBinding suggested = {XR_TYPE_INTERACTION_PROFILE_SUGGESTED_BINDING};
	suggested.interactionProfile = path(app, "/interaction_profiles/oculus/touch_controller");
	suggested.suggestedBindings = b.data();
	suggested.countSuggestedBindings = (uint32_t)b.size();
	if(!check(xrSuggestInteractionProfileBindings(app.instance, &suggested), "xrSuggestInteractionProfileBindings"))
		return false;

	for(int hand = 0; hand < 2; hand++)
	{
		XrActionSpaceCreateInfo spaceInfo = {XR_TYPE_ACTION_SPACE_CREATE_INFO};
		spaceInfo.action = app.aimPose;
		spaceInfo.subactionPath = app.handPath[hand];
		spaceInfo.poseInActionSpace.orientation.w = 1.0f;
		check(xrCreateActionSpace(app.session, &spaceInfo, &app.aimSpace[hand]), "xrCreateActionSpace");
	}

	XrSessionActionSetsAttachInfo attach = {XR_TYPE_SESSION_ACTION_SETS_ATTACH_INFO};
	attach.countActionSets = 1;
	attach.actionSets = &app.actionSet;
	return check(xrAttachSessionActionSets(app.session, &attach), "xrAttachSessionActionSets");
}

// Creates an RGBA image swapchain. Static images are written exactly once.
XrSwapchain createImageSwapchain(App &app, int w, int h, bool staticImage)
{
	if(w <= 0 || h <= 0)
		return XR_NULL_HANDLE;
	uint32_t formatCount = 0;
	xrEnumerateSwapchainFormats(app.session, 0, &formatCount, nullptr);
	std::vector<int64_t> formats(formatCount);
	xrEnumerateSwapchainFormats(app.session, formatCount, &formatCount, formats.data());
	int64_t format = 0;
	for(int64_t wanted : {(int64_t)GL_SRGB8_ALPHA8, (int64_t)GL_RGBA8})
	{
		for(int64_t f : formats)
			if(f == wanted && !format)
				format = f;
	}
	if(!format)
		return XR_NULL_HANDLE;

	XrSwapchainCreateInfo info = {XR_TYPE_SWAPCHAIN_CREATE_INFO};
	info.createFlags = staticImage ? XR_SWAPCHAIN_CREATE_STATIC_IMAGE_BIT : 0;
	info.usageFlags = XR_SWAPCHAIN_USAGE_SAMPLED_BIT | XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT;
	info.format = format;
	info.sampleCount = 1;
	info.width = (uint32_t)w;
	info.height = (uint32_t)h;
	info.faceCount = 1;
	info.arraySize = 1;
	info.mipCount = 1;
	XrSwapchain swapchain = XR_NULL_HANDLE;
	if(!check(xrCreateSwapchain(app.session, &info, &swapchain), "image: xrCreateSwapchain"))
		return XR_NULL_HANDLE;
	return swapchain;
}

// Writes RGBA pixels (top row first) into the next image of the swapchain.
bool uploadImage(XrSwapchain swapchain, const std::vector<uint8_t> &pixels, int w, int h)
{
	if(swapchain == XR_NULL_HANDLE || pixels.size() < (size_t)w * h * 4)
		return false;
	uint32_t imageCount = 0;
	xrEnumerateSwapchainImages(swapchain, 0, &imageCount, nullptr);
	std::vector<XrSwapchainImageOpenGLESKHR> images(imageCount, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
	xrEnumerateSwapchainImages(swapchain, imageCount, &imageCount, (XrSwapchainImageBaseHeader *)images.data());

	uint32_t index = 0;
	XrSwapchainImageWaitInfo wait = {XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
	wait.timeout = XR_INFINITE_DURATION;
	if(imageCount < 1 || XR_FAILED(xrAcquireSwapchainImage(swapchain, nullptr, &index)))
		return false;
	if(XR_FAILED(xrWaitSwapchainImage(swapchain, &wait)))
	{
		xrReleaseSwapchainImage(swapchain, nullptr);
		return false;
	}
	// The texture expects the bottom row first.
	std::vector<uint8_t> flipped(pixels.size());
	for(int y = 0; y < h; y++)
		memcpy(&flipped[(size_t)y * w * 4], &pixels[(size_t)(h - 1 - y) * w * 4], (size_t)w * 4);
	glBindTexture(GL_TEXTURE_2D, images[index].image);
	glPixelStorei(GL_UNPACK_ALIGNMENT, 1);
	glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, flipped.data());
	glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
	glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
	glBindTexture(GL_TEXTURE_2D, 0);
	glFinish();
	xrReleaseSwapchainImage(swapchain, nullptr);
	return true;
}

void initImages(App &app)
{
	if(app.hasEquirect && !app.envPixels.empty())
	{
		app.envSwapchain = createImageSwapchain(app, app.envWidth, app.envHeight, true);
		if(!uploadImage(app.envSwapchain, app.envPixels, app.envWidth, app.envHeight) && app.envSwapchain != XR_NULL_HANDLE)
		{
			xrDestroySwapchain(app.envSwapchain);
			app.envSwapchain = XR_NULL_HANDLE;
		}
	}
	app.envPixels.clear();
	app.envPixels.shrink_to_fit();
	LOGI("Images loaded: surroundings %d", app.envSwapchain != XR_NULL_HANDLE);
}

// Uploads a new overlay picture from Kotlin, if there is one. Runs on the XR thread.
void updateOverlay(App &app)
{
	std::vector<uint8_t> pixels;
	int w, h;
	{
		std::lock_guard<std::mutex> lock(app.overlayLock);
		if(!app.overlayDirty)
			return;
		app.overlayDirty = false;
		pixels.swap(app.overlayPending);
		w = app.overlayPendingWidth;
		h = app.overlayPendingHeight;
	}
	if(app.overlaySwapchain != XR_NULL_HANDLE && (w != app.overlayWidth || h != app.overlayHeight))
	{
		xrDestroySwapchain(app.overlaySwapchain);
		app.overlaySwapchain = XR_NULL_HANDLE;
	}
	if(app.overlaySwapchain == XR_NULL_HANDLE)
	{
		app.overlaySwapchain = createImageSwapchain(app, w, h, false);
		app.overlayWidth = w;
		app.overlayHeight = h;
	}
	uploadImage(app.overlaySwapchain, pixels, w, h);
}

// ---------------------------------------------------------------------------------------------
// Video through GL: decoder -> SurfaceTexture -> our shaders -> screen and glow swapchains.

// How much larger the glow is than the screen, in each direction.
const float kGlowScale = 2.5f;

const char *kVertexShader = R"(#version 300 es
out vec2 uv;
void main()
{
	vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
	uv = p;
	gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}
)";

// The screen: the picture itself. Values are written into an sRGB image, so they are
// made linear first. The last few percent towards the edge fade out over the glow.
const char *kScreenShader = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
// highp: with mediump the sample position can be off by about a pixel at 1920 wide,
// which leaves small text jagged.
precision highp float;
uniform samplerExternalOES tex;
uniform mat4 texMatrix;
uniform vec2 feather;
uniform vec2 warp;   // tanh edge compression per axis, 0 = none
in vec2 uv;
out vec4 color;
float bend(float t, float k) { return k > 0.001 ? tanh(k * t) / tanh(k) : t; }
void main()
{
	vec2 t = uv * 2.0 - 1.0;
	vec2 s = vec2(bend(t.x, warp.x), bend(t.y, warp.y)) * 0.5 + 0.5;
	vec3 c = texture(tex, (texMatrix * vec4(s, 0.0, 1.0)).xy).rgb;
	vec2 e = min(uv, 1.0 - uv);
	float a = feather.x > 0.0 ? smoothstep(0.0, feather.x, e.x) * smoothstep(0.0, feather.y, e.y) : 1.0;
	color = vec4(pow(c, vec3(2.2)) * a, a);
}
)";

// First blur step: average four taps of the video into a small texture.
const char *kDownExternalShader = R"(#version 300 es
#extension GL_OES_EGL_image_external_essl3 : require
precision mediump float;
uniform samplerExternalOES tex;
uniform mat4 texMatrix;
uniform vec2 texel;
in vec2 uv;
out vec4 color;
vec3 tap(vec2 o) { return texture(tex, (texMatrix * vec4(clamp(uv + o, 0.0, 1.0), 0.0, 1.0)).xy).rgb; }
void main()
{
	vec2 h = texel * 0.5;
	color = vec4((tap(vec2(-h.x, -h.y)) + tap(vec2(h.x, -h.y)) + tap(vec2(-h.x, h.y)) + tap(vec2(h.x, h.y))) * 0.25, 1.0);
}
)";

// Second blur step: 3x3 average into a tiny texture. Bilinear upscaling then makes it soft.
const char *kDownShader = R"(#version 300 es
precision mediump float;
uniform sampler2D tex;
uniform vec2 texel;
in vec2 uv;
out vec4 color;
void main()
{
	vec3 s = vec3(0.0);
	for(int y = -1; y <= 1; y++)
		for(int x = -1; x <= 1; x++)
			s += texture(tex, clamp(uv + vec2(float(x), float(y)) * texel, 0.0, 1.0)).rgb;
	color = vec4(s / 9.0, 1.0);
}
)";

// The glow: the blurred picture, aligned with the screen, continued past its edges with the
// edge colours and fading out with distance.
const char *kGlowShader = R"(#version 300 es
precision mediump float;
uniform sampler2D tex;
uniform vec2 scale;      // glow size / screen size
uniform float aspect;    // screen width / height
uniform float strength;
uniform vec2 warp;       // same edge compression as the screen, so rows and columns line up
uniform float floorFade; // how much of the glow is left far from the screen
in vec2 uv;
out vec4 color;
float bend(float t, float k) { return k > 0.001 ? tanh(k * clamp(t, -1.0, 1.0)) / tanh(k) : clamp(t, -1.0, 1.0); }
void main()
{
	vec2 v = (uv - 0.5) * scale + 0.5;
	vec2 outside = max(abs(v - 0.5) - 0.5, 0.0);
	float d = length(outside * vec2(aspect, 1.0));   // in screen heights
	float fade = 1.0 - smoothstep(0.0, 0.85, d);
	fade = mix(floorFade, 1.0, fade * fade);
	vec2 t = v * 2.0 - 1.0;
	vec2 s = vec2(bend(t.x, warp.x), bend(t.y, warp.y)) * 0.5 + 0.5;
	vec3 c = texture(tex, s).rgb * fade * strength;
	color = vec4(pow(c, vec3(2.2)), 1.0);
}
)";

GLuint compileProgram(const char *fragment, const char *name)
{
	auto compile = [&](GLenum type, const char *src) -> GLuint {
		GLuint sh = glCreateShader(type);
		glShaderSource(sh, 1, &src, nullptr);
		glCompileShader(sh);
		GLint ok = 0;
		glGetShaderiv(sh, GL_COMPILE_STATUS, &ok);
		if(!ok)
		{
			char log[512] = {};
			glGetShaderInfoLog(sh, sizeof(log), nullptr, log);
			LOGE("Shader %s: %s", name, log);
			glDeleteShader(sh);
			return 0;
		}
		return sh;
	};
	GLuint vs = compile(GL_VERTEX_SHADER, kVertexShader);
	GLuint fs = compile(GL_FRAGMENT_SHADER, fragment);
	if(!vs || !fs)
		return 0;
	GLuint prog = glCreateProgram();
	glAttachShader(prog, vs);
	glAttachShader(prog, fs);
	glLinkProgram(prog);
	glDeleteShader(vs);
	glDeleteShader(fs);
	GLint ok = 0;
	glGetProgramiv(prog, GL_LINK_STATUS, &ok);
	if(!ok)
	{
		LOGE("Program %s did not link", name);
		glDeleteProgram(prog);
		return 0;
	}
	return prog;
}

GLuint makeTexture(int w, int h)
{
	GLuint tex = 0;
	glGenTextures(1, &tex);
	glBindTexture(GL_TEXTURE_2D, tex);
	glTexStorage2D(GL_TEXTURE_2D, 1, GL_RGBA8, w, h);
	glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
	glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
	glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
	glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
	glBindTexture(GL_TEXTURE_2D, 0);
	return tex;
}

bool enumerateImages(XrSwapchain swapchain, std::vector<XrSwapchainImageOpenGLESKHR> &images)
{
	uint32_t count = 0;
	if(XR_FAILED(xrEnumerateSwapchainImages(swapchain, 0, &count, nullptr)) || count == 0)
		return false;
	images.assign(count, {XR_TYPE_SWAPCHAIN_IMAGE_OPENGL_ES_KHR});
	return XR_SUCCEEDED(xrEnumerateSwapchainImages(swapchain, count, &count, (XrSwapchainImageBaseHeader *)images.data()));
}

void destroyVideoGl(App &app, JNIEnv *env)
{
	auto &g = app.gl;
	if(g.surfaceTexture)
	{
		env->CallVoidMethod(g.surfaceTexture, g.release);
		if(env->ExceptionCheck())
			env->ExceptionClear();
		env->DeleteGlobalRef(g.surfaceTexture);
		g.surfaceTexture = nullptr;
	}
	if(g.matrixArray)
	{
		env->DeleteGlobalRef(g.matrixArray);
		g.matrixArray = nullptr;
	}
	if(g.screenSwapchain != XR_NULL_HANDLE)
		xrDestroySwapchain(g.screenSwapchain);
	if(g.glowSwapchain != XR_NULL_HANDLE)
		xrDestroySwapchain(g.glowSwapchain);
	g.screenSwapchain = g.glowSwapchain = XR_NULL_HANDLE;
	g.screenImages.clear();
	g.glowImages.clear();
	GLuint programs[] = {g.progScreen, g.progDownExternal, g.progDown, g.progGlow};
	for(GLuint p : programs)
		if(p)
			glDeleteProgram(p);
	g.progScreen = g.progDownExternal = g.progDown = g.progGlow = 0;
	if(g.externalTex)
		glDeleteTextures(1, &g.externalTex);
	glDeleteTextures(2, g.small);
	g.externalTex = g.small[0] = g.small[1] = 0;
	if(g.fbo)
		glDeleteFramebuffers(1, &g.fbo);
	if(g.vao)
		glDeleteVertexArrays(1, &g.vao);
	g.fbo = g.vao = 0;
	app.usingGl = false;
}

bool createVideoGl(App &app, JNIEnv *env)
{
	auto &g = app.gl;
	int w = app.wantedVideoWidth.load(), h = app.wantedVideoHeight.load();

	g.progScreen = compileProgram(kScreenShader, "screen");
	g.progDownExternal = compileProgram(kDownExternalShader, "down external");
	g.progDown = compileProgram(kDownShader, "down");
	g.progGlow = compileProgram(kGlowShader, "glow");
	if(!g.progScreen || !g.progDownExternal || !g.progDown || !g.progGlow)
		return false;
	glGenVertexArrays(1, &g.vao);
	glGenFramebuffers(1, &g.fbo);
	for(int i = 0; i < 2; i++)
		g.small[i] = makeTexture(g.smallW[i], g.smallH[i]);

	glGenTextures(1, &g.externalTex);
	glBindTexture(GL_TEXTURE_EXTERNAL_OES, g.externalTex);
	glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MIN_FILTER, GL_LINEAR);
	glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_MAG_FILTER, GL_LINEAR);
	glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
	glTexParameteri(GL_TEXTURE_EXTERNAL_OES, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
	glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);

	// SurfaceTexture on this thread's GL context, and a Surface for the decoder.
	jclass stClass = env->FindClass("android/graphics/SurfaceTexture");
	jclass surfaceClass = env->FindClass("android/view/Surface");
	if(!stClass || !surfaceClass)
	{
		env->ExceptionClear();
		return false;
	}
	jmethodID stInit = env->GetMethodID(stClass, "<init>", "(I)V");
	jmethodID setSize = env->GetMethodID(stClass, "setDefaultBufferSize", "(II)V");
	g.updateTexImage = env->GetMethodID(stClass, "updateTexImage", "()V");
	g.getTransformMatrix = env->GetMethodID(stClass, "getTransformMatrix", "([F)V");
	g.release = env->GetMethodID(stClass, "release", "()V");
	jmethodID surfaceInit = env->GetMethodID(surfaceClass, "<init>", "(Landroid/graphics/SurfaceTexture;)V");
	jobject st = env->NewObject(stClass, stInit, (jint)g.externalTex);
	if(env->ExceptionCheck() || !st)
	{
		env->ExceptionClear();
		return false;
	}
	env->CallVoidMethod(st, setSize, w, h);
	jobject surface = env->NewObject(surfaceClass, surfaceInit, st);
	if(env->ExceptionCheck() || !surface)
	{
		env->ExceptionClear();
		env->DeleteLocalRef(st);
		return false;
	}
	g.surfaceTexture = env->NewGlobalRef(st);
	app.videoSurface = env->NewGlobalRef(surface);
	env->DeleteLocalRef(st);
	env->DeleteLocalRef(surface);
	env->DeleteLocalRef(stClass);
	env->DeleteLocalRef(surfaceClass);
	jfloatArray matrix = env->NewFloatArray(16);
	g.matrixArray = (jfloatArray)env->NewGlobalRef(matrix);
	env->DeleteLocalRef(matrix);

	g.screenSwapchain = createImageSwapchain(app, w, h, false);
	g.glowSwapchain = createImageSwapchain(app, g.glowW, g.glowH, false);
	if(g.screenSwapchain == XR_NULL_HANDLE || g.glowSwapchain == XR_NULL_HANDLE
		|| !enumerateImages(g.screenSwapchain, g.screenImages) || !enumerateImages(g.glowSwapchain, g.glowImages))
		return false;

	app.videoWidth = w;
	app.videoHeight = h;
	app.usingGl = true;
	LOGI("Video through GL, %dx%d", w, h);
	return true;
}

void drawInto(App &app, GLuint target, int w, int h)
{
	glBindFramebuffer(GL_FRAMEBUFFER, app.gl.fbo);
	glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, target, 0);
	glViewport(0, 0, w, h);
	glBindVertexArray(app.gl.vao);
	glDrawArrays(GL_TRIANGLES, 0, 3);
}

// Acquires the next image of a swapchain and returns its GL texture, or 0.
GLuint acquire(XrSwapchain swapchain, const std::vector<XrSwapchainImageOpenGLESKHR> &images)
{
	uint32_t index = 0;
	if(XR_FAILED(xrAcquireSwapchainImage(swapchain, nullptr, &index)))
		return 0;
	XrSwapchainImageWaitInfo wait = {XR_TYPE_SWAPCHAIN_IMAGE_WAIT_INFO};
	wait.timeout = XR_INFINITE_DURATION;
	if(XR_FAILED(xrWaitSwapchainImage(swapchain, &wait)) || index >= images.size())
	{
		xrReleaseSwapchainImage(swapchain, nullptr);
		return 0;
	}
	return images[index].image;
}

/**
 * Latches the newest decoded frame and draws the screen (and, with `glow`, the glow) for this
 * frame. scaleX/Y: glow size relative to the screen. Returns false when nothing could be drawn.
 */
bool renderVideoGl(App &app, JNIEnv *env, bool glow, float scaleX, float scaleY, float strength,
	bool immersive)
{
	float warpX = immersive ? kImmersiveWarpX : 0.0f, warpY = immersive ? kImmersiveWarpY : 0.0f;
	auto &g = app.gl;
	env->CallVoidMethod(g.surfaceTexture, g.updateTexImage);
	if(env->ExceptionCheck())
	{
		env->ExceptionClear();
		return false;
	}
	env->CallVoidMethod(g.surfaceTexture, g.getTransformMatrix, g.matrixArray);
	env->GetFloatArrayRegion(g.matrixArray, 0, 16, g.texMatrix);

	glDisable(GL_BLEND);
	glDisable(GL_DEPTH_TEST);
	glDisable(GL_SCISSOR_TEST);
	glActiveTexture(GL_TEXTURE0);

	GLuint screen = acquire(g.screenSwapchain, g.screenImages);
	if(!screen)
		return false;
	glUseProgram(g.progScreen);
	glBindTexture(GL_TEXTURE_EXTERNAL_OES, g.externalTex);
	glUniform1i(glGetUniformLocation(g.progScreen, "tex"), 0);
	glUniformMatrix4fv(glGetUniformLocation(g.progScreen, "texMatrix"), 1, GL_FALSE, g.texMatrix);
	// With the glow behind it, the screen's border melts into it over 1.5% of its size.
	float aspect = (float)app.videoWidth / (float)app.videoHeight;
	glUniform2f(glGetUniformLocation(g.progScreen, "feather"), glow ? 0.015f : 0.0f, glow ? 0.015f * aspect : 0.0f);
	glUniform2f(glGetUniformLocation(g.progScreen, "warp"), warpX, warpY);
	drawInto(app, screen, app.videoWidth, app.videoHeight);
	xrReleaseSwapchainImage(g.screenSwapchain, nullptr);

	if(glow)
	{
		glUseProgram(g.progDownExternal);
		glUniform1i(glGetUniformLocation(g.progDownExternal, "tex"), 0);
		glUniformMatrix4fv(glGetUniformLocation(g.progDownExternal, "texMatrix"), 1, GL_FALSE, g.texMatrix);
		glUniform2f(glGetUniformLocation(g.progDownExternal, "texel"), 1.0f / g.smallW[0], 1.0f / g.smallH[0]);
		drawInto(app, g.small[0], g.smallW[0], g.smallH[0]);

		glUseProgram(g.progDown);
		glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
		glBindTexture(GL_TEXTURE_2D, g.small[0]);
		glUniform1i(glGetUniformLocation(g.progDown, "tex"), 0);
		glUniform2f(glGetUniformLocation(g.progDown, "texel"), 1.0f / g.smallW[0] * 4.0f, 1.0f / g.smallH[0] * 4.0f);
		drawInto(app, g.small[1], g.smallW[1], g.smallH[1]);

		GLuint glowImage = acquire(g.glowSwapchain, g.glowImages);
		if(glowImage)
		{
			glUseProgram(g.progGlow);
			glBindTexture(GL_TEXTURE_2D, g.small[1]);
			glUniform1i(glGetUniformLocation(g.progGlow, "tex"), 0);
			glUniform2f(glGetUniformLocation(g.progGlow, "scale"), scaleX, scaleY);
			glUniform1f(glGetUniformLocation(g.progGlow, "aspect"), aspect);
			glUniform1f(glGetUniformLocation(g.progGlow, "strength"), strength);
			glUniform2f(glGetUniformLocation(g.progGlow, "warp"), warpX, warpY);
			glUniform1f(glGetUniformLocation(g.progGlow, "floorFade"), immersive ? kImmersiveGlowFloor : 0.0f);
			drawInto(app, glowImage, g.glowW, g.glowH);
			xrReleaseSwapchainImage(g.glowSwapchain, nullptr);
		}
		glBindTexture(GL_TEXTURE_2D, 0);
	}
	glBindTexture(GL_TEXTURE_EXTERNAL_OES, 0);
	glBindFramebuffer(GL_FRAMEBUFFER, 0);
	glUseProgram(0);
	// The compositor reads these images on its own; make sure the GPU is done first.
	glFlush();
	return true;
}

// Creates the Android surface the video decoder writes into, at the size of the stream.
bool createSurfaceVideoSwapchain(App &app, JNIEnv *env);

/** Video output for the decoder: through GL when the glow is wanted, else straight into a surface swapchain. */
bool createVideoSwapchain(App &app, JNIEnv *env)
{
	if(app.wantGl)
	{
		if(createVideoGl(app, env))
			return true;
		LOGE("Video through GL failed, using the direct surface");
		destroyVideoGl(app, env);
		if(app.videoSurface)
			env->DeleteGlobalRef(app.videoSurface);
		app.videoSurface = nullptr;
		app.wantGl = false;
	}
	return createSurfaceVideoSwapchain(app, env);
}

bool createSurfaceVideoSwapchain(App &app, JNIEnv *env)
{
	PFN_xrCreateSwapchainAndroidSurfaceKHR createSurfaceSwapchain = nullptr;
	xrGetInstanceProcAddr(app.instance, "xrCreateSwapchainAndroidSurfaceKHR", (PFN_xrVoidFunction *)&createSurfaceSwapchain);
	XrSwapchainCreateInfo swapchainInfo = {XR_TYPE_SWAPCHAIN_CREATE_INFO};
	swapchainInfo.usageFlags = XR_SWAPCHAIN_USAGE_SAMPLED_BIT | XR_SWAPCHAIN_USAGE_COLOR_ATTACHMENT_BIT;
	// Video decoders work in 16-pixel blocks: 1080p arrives as 1088 rows with 8 rows of black
	// padding at the bottom. Allocate the padded size and show only the real rows,
	// otherwise the padding is squeezed into the picture as a black band at the bottom.
	int wantedHeight = app.wantedVideoHeight.load();
	swapchainInfo.width = (uint32_t)app.wantedVideoWidth.load();
	swapchainInfo.height = (uint32_t)((wantedHeight + 15) / 16 * 16);
	jobject surface = nullptr;
	if(!createSurfaceSwapchain || !check(createSurfaceSwapchain(app.session, &swapchainInfo, &app.videoSwapchain, &surface), "xrCreateSwapchainAndroidSurfaceKHR"))
		return false;
	app.videoWidth = (int)swapchainInfo.width;
	app.videoHeight = wantedHeight;
	// The Quest runtime hands out a global reference here. It is not ours to delete:
	// DeleteLocalRef on it aborts the app under CheckJNI. Keep our own reference and leave it.
	app.videoSurface = env->NewGlobalRef(surface);
	LOGI("Video surface %dx%d", app.videoWidth, app.videoHeight);
	return true;
}

void destroyVideoSwapchain(App &app, JNIEnv *env)
{
	if(app.usingGl)
	{
		destroyVideoGl(app, env);
		if(app.videoSurface)
			env->DeleteGlobalRef(app.videoSurface);
		app.videoSurface = nullptr;
		return;
	}
	if(app.videoSwapchain != XR_NULL_HANDLE)
		xrDestroySwapchain(app.videoSwapchain);
	app.videoSwapchain = XR_NULL_HANDLE;
	if(app.videoSurface)
		env->DeleteGlobalRef(app.videoSurface);
	app.videoSurface = nullptr;
}

void loadPassthrough(App &app)
{
	if(!app.hasPassthrough)
		return;
	auto get = [&](const char *name, PFN_xrVoidFunction *fn) {
		xrGetInstanceProcAddr(app.instance, name, fn);
		return *fn != nullptr;
	};
	app.hasPassthrough =
		get("xrCreatePassthroughFB", (PFN_xrVoidFunction *)&app.createPassthrough)
		&& get("xrDestroyPassthroughFB", (PFN_xrVoidFunction *)&app.destroyPassthrough)
		&& get("xrPassthroughStartFB", (PFN_xrVoidFunction *)&app.passthroughStart)
		&& get("xrPassthroughPauseFB", (PFN_xrVoidFunction *)&app.passthroughPause)
		&& get("xrCreatePassthroughLayerFB", (PFN_xrVoidFunction *)&app.createPassthroughLayer)
		&& get("xrDestroyPassthroughLayerFB", (PFN_xrVoidFunction *)&app.destroyPassthroughLayer)
		&& get("xrPassthroughLayerResumeFB", (PFN_xrVoidFunction *)&app.passthroughLayerResume)
		&& get("xrPassthroughLayerPauseFB", (PFN_xrVoidFunction *)&app.passthroughLayerPause)
		&& get("xrPassthroughLayerSetStyleFB", (PFN_xrVoidFunction *)&app.passthroughLayerSetStyle);
}

// Starts or pauses the camera view of the real room. Returns whether it is running.
bool setPassthrough(App &app, bool on, float opacity)
{
	if(!app.hasPassthrough)
		return false;
	if(on && app.passthrough == XR_NULL_HANDLE)
	{
		XrPassthroughCreateInfoFB info = {XR_TYPE_PASSTHROUGH_CREATE_INFO_FB};
		if(!check(app.createPassthrough(app.session, &info, &app.passthrough), "xrCreatePassthroughFB"))
		{
			app.hasPassthrough = false;
			return false;
		}
		XrPassthroughLayerCreateInfoFB layerInfo = {XR_TYPE_PASSTHROUGH_LAYER_CREATE_INFO_FB};
		layerInfo.passthrough = app.passthrough;
		layerInfo.purpose = XR_PASSTHROUGH_LAYER_PURPOSE_RECONSTRUCTION_FB;
		if(!check(app.createPassthroughLayer(app.session, &layerInfo, &app.passthroughLayer), "xrCreatePassthroughLayerFB"))
		{
			app.destroyPassthrough(app.passthrough);
			app.passthrough = XR_NULL_HANDLE;
			app.hasPassthrough = false;
			return false;
		}
	}
	if(on != app.passthroughRunning && app.passthrough != XR_NULL_HANDLE)
	{
		if(on)
		{
			app.passthroughStart(app.passthrough);
			app.passthroughLayerResume(app.passthroughLayer);
		}
		else
		{
			app.passthroughLayerPause(app.passthroughLayer);
			app.passthroughPause(app.passthrough);
		}
		app.passthroughRunning = on;
	}
	if(on && opacity != app.passthroughOpacity)
	{
		// A dimmed room keeps the eyes on the game.
		XrPassthroughStyleFB style = {XR_TYPE_PASSTHROUGH_STYLE_FB};
		style.textureOpacityFactor = opacity < 0.0f ? 0.0f : (opacity > 1.0f ? 1.0f : opacity);
		style.edgeColor = {0.0f, 0.0f, 0.0f, 0.0f};
		app.passthroughLayerSetStyle(app.passthroughLayer, &style);
		app.passthroughOpacity = opacity;
	}
	return app.passthroughRunning;
}

void destroyPassthrough(App &app)
{
	if(app.passthroughLayer != XR_NULL_HANDLE)
		app.destroyPassthroughLayer(app.passthroughLayer);
	if(app.passthrough != XR_NULL_HANDLE)
		app.destroyPassthrough(app.passthrough);
	app.passthroughLayer = XR_NULL_HANDLE;
	app.passthrough = XR_NULL_HANDLE;
	app.passthroughRunning = false;
}

bool initXr(App &app, JNIEnv *env)
{
	XrLoaderInitInfoAndroidKHR loaderInfo = {XR_TYPE_LOADER_INIT_INFO_ANDROID_KHR};
	loaderInfo.applicationVM = app.vm;
	loaderInfo.applicationContext = app.activity;
	PFN_xrInitializeLoaderKHR initLoader = nullptr;
	xrGetInstanceProcAddr(XR_NULL_HANDLE, "xrInitializeLoaderKHR", (PFN_xrVoidFunction *)&initLoader);
	if(!initLoader || !check(initLoader((XrLoaderInitInfoBaseHeaderKHR *)&loaderInfo), "xrInitializeLoaderKHR"))
		return false;

	std::vector<const char *> extensions = {
		XR_KHR_ANDROID_CREATE_INSTANCE_EXTENSION_NAME,
		XR_KHR_OPENGL_ES_ENABLE_EXTENSION_NAME,
		XR_KHR_ANDROID_SURFACE_SWAPCHAIN_EXTENSION_NAME,
		XR_KHR_COMPOSITION_LAYER_CYLINDER_EXTENSION_NAME,
	};
	// Only enable optional extensions if the headset knows them, otherwise startup fails.
	{
		uint32_t count = 0;
		xrEnumerateInstanceExtensionProperties(nullptr, 0, &count, nullptr);
		std::vector<XrExtensionProperties> available(count, {XR_TYPE_EXTENSION_PROPERTIES});
		xrEnumerateInstanceExtensionProperties(nullptr, count, &count, available.data());
		auto has = [&](const char *name) {
			for(auto &e : available)
				if(!strcmp(e.extensionName, name))
					return true;
			return false;
		};
		if((app.hasImageLayout = has(XR_FB_COMPOSITION_LAYER_IMAGE_LAYOUT_EXTENSION_NAME)))
			extensions.push_back(XR_FB_COMPOSITION_LAYER_IMAGE_LAYOUT_EXTENSION_NAME);
		// Sharpening (XR_FB_composition_layer_settings) stays off: on the Quest 3 it put
		// a bright circle over the picture, and screenshots turned black.
		app.hasLayerSettings = false;
		if((app.hasColorScale = has(XR_KHR_COMPOSITION_LAYER_COLOR_SCALE_BIAS_EXTENSION_NAME)))
			extensions.push_back(XR_KHR_COMPOSITION_LAYER_COLOR_SCALE_BIAS_EXTENSION_NAME);
		if((app.hasEquirect = has(XR_KHR_COMPOSITION_LAYER_EQUIRECT2_EXTENSION_NAME)))
			extensions.push_back(XR_KHR_COMPOSITION_LAYER_EQUIRECT2_EXTENSION_NAME);
		if((app.hasPassthrough = has(XR_FB_PASSTHROUGH_EXTENSION_NAME)))
			extensions.push_back(XR_FB_PASSTHROUGH_EXTENSION_NAME);
		LOGI("Extensions: image layout %d, sharpening %d, dimming %d, passthrough %d", app.hasImageLayout, app.hasLayerSettings, app.hasColorScale, app.hasPassthrough);
	}
	XrInstanceCreateInfoAndroidKHR androidInfo = {XR_TYPE_INSTANCE_CREATE_INFO_ANDROID_KHR};
	androidInfo.applicationVM = app.vm;
	androidInfo.applicationActivity = app.activity;
	XrInstanceCreateInfo instanceInfo = {XR_TYPE_INSTANCE_CREATE_INFO};
	instanceInfo.next = &androidInfo;
	strcpy(instanceInfo.applicationInfo.applicationName, "VIE City VR");
	instanceInfo.applicationInfo.applicationVersion = 1;
	strcpy(instanceInfo.applicationInfo.engineName, "viecity");
	instanceInfo.applicationInfo.apiVersion = XR_MAKE_VERSION(1, 0, 34);
	instanceInfo.enabledExtensionCount = (uint32_t)extensions.size();
	instanceInfo.enabledExtensionNames = extensions.data();
	if(!check(xrCreateInstance(&instanceInfo, &app.instance), "xrCreateInstance"))
		return false;

	XrSystemGetInfo systemInfo = {XR_TYPE_SYSTEM_GET_INFO};
	systemInfo.formFactor = XR_FORM_FACTOR_HEAD_MOUNTED_DISPLAY;
	if(!check(xrGetSystem(app.instance, &systemInfo, &app.systemId), "xrGetSystem"))
		return false;

	PFN_xrGetOpenGLESGraphicsRequirementsKHR getRequirements = nullptr;
	xrGetInstanceProcAddr(app.instance, "xrGetOpenGLESGraphicsRequirementsKHR", (PFN_xrVoidFunction *)&getRequirements);
	XrGraphicsRequirementsOpenGLESKHR requirements = {XR_TYPE_GRAPHICS_REQUIREMENTS_OPENGL_ES_KHR};
	if(!getRequirements || !check(getRequirements(app.instance, app.systemId, &requirements), "GraphicsRequirements"))
		return false;

	XrGraphicsBindingOpenGLESAndroidKHR binding = {XR_TYPE_GRAPHICS_BINDING_OPENGL_ES_ANDROID_KHR};
	binding.display = app.eglDisplay;
	binding.config = app.eglConfig;
	binding.context = app.eglContext;
	XrSessionCreateInfo sessionInfo = {XR_TYPE_SESSION_CREATE_INFO};
	sessionInfo.next = &binding;
	sessionInfo.systemId = app.systemId;
	if(!check(xrCreateSession(app.instance, &sessionInfo, &app.session), "xrCreateSession"))
		return false;

	XrReferenceSpaceCreateInfo spaceInfo = {XR_TYPE_REFERENCE_SPACE_CREATE_INFO};
	spaceInfo.poseInReferenceSpace.orientation.w = 1.0f;
	spaceInfo.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_LOCAL;
	if(!check(xrCreateReferenceSpace(app.session, &spaceInfo, &app.localSpace), "LOCAL"))
		return false;
	spaceInfo.referenceSpaceType = XR_REFERENCE_SPACE_TYPE_VIEW;
	if(!check(xrCreateReferenceSpace(app.session, &spaceInfo, &app.viewSpace), "VIEW"))
		return false;

	if(!createVideoSwapchain(app, env))
		return false;

	loadPassthrough(app);
	initImages(app);
	return initActions(app);
}

float readFloat(App &app, XrAction action, int hand)
{
	XrActionStateGetInfo info = {XR_TYPE_ACTION_STATE_GET_INFO};
	info.action = action;
	info.subactionPath = app.handPath[hand];
	XrActionStateFloat state = {XR_TYPE_ACTION_STATE_FLOAT};
	xrGetActionStateFloat(app.session, &info, &state);
	return state.isActive ? state.currentState : 0.0f;
}

bool readBool(App &app, XrAction action, XrPath subaction)
{
	XrActionStateGetInfo info = {XR_TYPE_ACTION_STATE_GET_INFO};
	info.action = action;
	info.subactionPath = subaction;
	XrActionStateBoolean state = {XR_TYPE_ACTION_STATE_BOOLEAN};
	xrGetActionStateBoolean(app.session, &info, &state);
	return state.isActive && state.currentState;
}

bool locate(XrSpace space, XrSpace base, XrTime time, float *quat, float *pos)
{
	XrSpaceLocation loc = {XR_TYPE_SPACE_LOCATION};
	if(XR_FAILED(xrLocateSpace(space, base, time, &loc)))
		return false;
	if(!(loc.locationFlags & XR_SPACE_LOCATION_ORIENTATION_VALID_BIT))
		return false;
	quat[0] = loc.pose.orientation.x;
	quat[1] = loc.pose.orientation.y;
	quat[2] = loc.pose.orientation.z;
	quat[3] = loc.pose.orientation.w;
	pos[0] = loc.pose.position.x;
	pos[1] = loc.pose.position.y;
	pos[2] = loc.pose.position.z;
	return true;
}

void readInput(App &app, XrTime time, float *f)
{
	XrActiveActionSet active = {app.actionSet, XR_NULL_PATH};
	XrActionsSyncInfo sync = {XR_TYPE_ACTIONS_SYNC_INFO};
	sync.countActiveActionSets = 1;
	sync.activeActionSets = &active;
	xrSyncActions(app.session, &sync);

	int valid = 0;
	if(locate(app.viewSpace, app.localSpace, time, f + F_HEAD_QUAT, f + F_HEAD_POS))
		valid |= VALID_HEAD;
	if(locate(app.aimSpace[1], app.localSpace, time, f + F_RIGHT_QUAT, f + F_RIGHT_POS))
		valid |= VALID_RIGHT;
	if(locate(app.aimSpace[0], app.localSpace, time, f + F_LEFT_QUAT, f + F_LEFT_POS))
		valid |= VALID_LEFT;
	f[F_VALID] = (float)valid;

	for(int hand = 0; hand < 2; hand++)
	{
		XrActionStateGetInfo info = {XR_TYPE_ACTION_STATE_GET_INFO};
		info.action = app.stick;
		info.subactionPath = app.handPath[hand];
		XrActionStateVector2f state = {XR_TYPE_ACTION_STATE_VECTOR2F};
		xrGetActionStateVector2f(app.session, &info, &state);
		f[hand == 0 ? F_LX : F_RX] = state.isActive ? state.currentState.x : 0.0f;
		f[hand == 0 ? F_LY : F_RY] = state.isActive ? state.currentState.y : 0.0f;
	}
	f[F_LTRIG] = readFloat(app, app.trigger, 0);
	f[F_RTRIG] = readFloat(app, app.trigger, 1);
	f[F_LGRIP] = readFloat(app, app.grip, 0);
	f[F_RGRIP] = readFloat(app, app.grip, 1);

	int buttons = 0;
	if(readBool(app, app.btnA, XR_NULL_PATH)) buttons |= BTN_A;
	if(readBool(app, app.btnB, XR_NULL_PATH)) buttons |= BTN_B;
	if(readBool(app, app.btnX, XR_NULL_PATH)) buttons |= BTN_X;
	if(readBool(app, app.btnY, XR_NULL_PATH)) buttons |= BTN_Y;
	if(readBool(app, app.btnMenu, XR_NULL_PATH)) buttons |= BTN_MENU;
	if(readBool(app, app.stickClick, app.handPath[0])) buttons |= BTN_LSTICK;
	if(readBool(app, app.stickClick, app.handPath[1])) buttons |= BTN_RSTICK;
	f[F_BUTTONS] = (float)buttons;
}

void applyHaptics(App &app)
{
	for(int hand = 0; hand < 2; hand++)
	{
		if(!app.haptic.pending[hand].exchange(false))
			continue;
		XrHapticActionInfo info = {XR_TYPE_HAPTIC_ACTION_INFO};
		info.action = app.vibrate;
		info.subactionPath = app.handPath[hand];
		float amplitude = app.haptic.amplitude[hand].load();
		if(amplitude <= 0.0f)
		{
			xrStopHapticFeedback(app.session, &info);
			continue;
		}
		XrHapticVibration vibration = {XR_TYPE_HAPTIC_VIBRATION};
		vibration.amplitude = amplitude > 1.0f ? 1.0f : amplitude;
		vibration.duration = (XrDuration)app.haptic.durationMs[hand].load() * 1000000LL;
		vibration.frequency = XR_FREQUENCY_UNSPECIFIED;
		xrApplyHapticFeedback(app.session, &info, (const XrHapticBaseHeader *)&vibration);
	}
}

void headAngles(const float *q, float &yaw, float &pitch)
{
	float x = q[0], y = q[1], z = q[2], w = q[3];
	// View direction = q * (0, 0, -1)
	float fx = -(2.0f * (x * z + w * y));
	float fy = -(2.0f * (y * z - w * x));
	float fz = -(1.0f - 2.0f * (x * x + y * y));
	yaw = atan2f(-fx, -fz);
	pitch = asinf(fy > 1.0f ? 1.0f : (fy < -1.0f ? -1.0f : fy));
}

// Moves the screen: on recenter straight in front of the head, in follow mode smoothly behind it.
void updateScreen(App &app, const float *headQuat, const float *headPos, XrTime time, bool snap)
{
	Screen &sc = app.screen;
	float yaw, pitch;
	headAngles(headQuat, yaw, pitch);
	float dt = sc.lastTime ? (float)((double)(time - sc.lastTime) / 1e9) : 0.0f;
	sc.lastTime = time;

	if(snap)
	{
		sc.yaw = yaw;
		sc.pitch = sc.follow ? pitch : 0.0f;
		memcpy(sc.pos, headPos, sizeof(sc.pos));
		return;
	}
	if(!sc.follow)
		return;

	float tau = sc.followTau.load();
	float k = (tau <= 0.001f || dt <= 0.0f) ? 1.0f : 1.0f - expf(-dt / tau);
	float dYaw = yaw - sc.yaw;
	while(dYaw > (float)M_PI) dYaw -= 2.0f * (float)M_PI;
	while(dYaw < -(float)M_PI) dYaw += 2.0f * (float)M_PI;
	sc.yaw += dYaw * k;
	sc.pitch += (pitch - sc.pitch) * k;
	for(int i = 0; i < 3; i++)
		sc.pos[i] += (headPos[i] - sc.pos[i]) * k;
}

void handleEvents(App &app, bool &exitLoop)
{
	XrEventDataBuffer event = {XR_TYPE_EVENT_DATA_BUFFER};
	while(xrPollEvent(app.instance, &event) == XR_SUCCESS)
	{
		if(event.type == XR_TYPE_EVENT_DATA_SESSION_STATE_CHANGED)
		{
			auto *changed = (XrEventDataSessionStateChanged *)&event;
			switch(changed->state)
			{
				case XR_SESSION_STATE_READY:
				{
					XrSessionBeginInfo begin = {XR_TYPE_SESSION_BEGIN_INFO};
					begin.primaryViewConfigurationType = XR_VIEW_CONFIGURATION_TYPE_PRIMARY_STEREO;
					app.sessionRunning = check(xrBeginSession(app.session, &begin), "xrBeginSession");
					app.recenterRequested = true;
					break;
				}
				case XR_SESSION_STATE_STOPPING:
					xrEndSession(app.session);
					app.sessionRunning = false;
					break;
				case XR_SESSION_STATE_EXITING:
				case XR_SESSION_STATE_LOSS_PENDING:
					exitLoop = true;
					break;
				default:
					break;
			}
		}
		else if(event.type == XR_TYPE_EVENT_DATA_INSTANCE_LOSS_PENDING)
			exitLoop = true;
		event = {XR_TYPE_EVENT_DATA_BUFFER};
	}
}

// Places a pose at an offset given in the screen's own space.
XrVector3f offsetFromScreen(const App &app, const XrQuaternionf &q, const float v[3])
{
	// v' = v + 2w(q x v) + 2 q x (q x v)
	float cx = q.y * v[2] - q.z * v[1], cy = q.z * v[0] - q.x * v[2], cz = q.x * v[1] - q.y * v[0];
	float dx = q.y * cz - q.z * cy, dy = q.z * cx - q.x * cz, dz = q.x * cy - q.y * cx;
	XrVector3f p;
	p.x = app.screen.pos[0] + v[0] + 2.0f * (q.w * cx + dx);
	p.y = app.screen.pos[1] + v[1] + 2.0f * (q.w * cy + dy);
	p.z = app.screen.pos[2] + v[2] + 2.0f * (q.w * cz + dz);
	return p;
}

/**
 * Cylinder radius and arc for a screen at `distance` that looks `angle` wide, bent by `curve`.
 * curve 1 puts the eyes at the cylinder's centre; smaller values use a larger cylinder whose
 * centre lies `radius - distance` behind the head.
 */
void curvedScreen(float distance, float angle, float curve, float &radius, float &centralAngle)
{
	radius = distance / curve;
	float back = radius - distance;
	float target = angle * 0.5f;
	// Visual half-angle of the arc end grows with the arc's half-angle: find it by bisection.
	float lo = 0.0f, hi = (float)M_PI * 0.999f;
	for(int i = 0; i < 40; i++)
	{
		float mid = 0.5f * (lo + hi);
		float seen = atan2f(radius * sinf(mid), radius * cosf(mid) - back);
		if(seen < target)
			lo = mid;
		else
			hi = mid;
	}
	centralAngle = lo + hi;
}

void callVoid(JNIEnv *env, jobject obj, jmethodID method)
{
	env->CallVoidMethod(obj, method);
	if(env->ExceptionCheck())
	{
		env->ExceptionDescribe();
		env->ExceptionClear();
	}
}

void threadMain(App *appPtr)
{
	App &app = *appPtr;
	JNIEnv *env = nullptr;
	app.vm->AttachCurrentThread(&env, nullptr);

	bool ok = initEgl(app) && initXr(app, env);
	if(ok)
	{
		env->CallVoidMethod(app.activity, app.onSurface, app.videoSurface);
		// A pending Java exception would abort the process at the next JNI call.
		if(env->ExceptionCheck())
		{
			env->ExceptionDescribe();
			env->ExceptionClear();
		}
	}
	else
		LOGE("Starting the XR layer failed");

	jfloatArray localArray = env->NewFloatArray(F_COUNT);
	jfloatArray frameArray = (jfloatArray)env->NewGlobalRef(localArray);
	env->DeleteLocalRef(localArray);
	float f[F_COUNT] = {};
	bool exitLoop = !ok;
	bool exitAsked = false;

	while(!exitLoop)
	{
		handleEvents(app, exitLoop);
		if(app.stopRequested && !exitAsked)
		{
			exitAsked = true;
			if(app.sessionRunning)
				xrRequestExitSession(app.session);
			else
				break;
		}

		// New stream resolution: Kotlin has already detached the decoder from the old surface.
		if(app.rebuildVideo.exchange(false) || app.wantedVideoWidth != app.videoWidth || app.wantedVideoHeight != app.videoHeight || app.wantGl != app.usingGl)
		{
			destroyVideoSwapchain(app, env);
			if(createVideoSwapchain(app, env))
			{
				env->CallVoidMethod(app.activity, app.onSurface, app.videoSurface);
				if(env->ExceptionCheck())
				{
					env->ExceptionDescribe();
					env->ExceptionClear();
				}
			}
			else
				break;
		}

		if(!app.sessionRunning)
		{
			std::this_thread::sleep_for(std::chrono::milliseconds(20));
			continue;
		}

		XrFrameState frameState = {XR_TYPE_FRAME_STATE};
		if(XR_FAILED(xrWaitFrame(app.session, nullptr, &frameState)))
			break;
		xrBeginFrame(app.session, nullptr);

		readInput(app, frameState.predictedDisplayTime, f);
		applyHaptics(app);
		updateOverlay(app);
		if((int)f[F_VALID] & VALID_HEAD)
			updateScreen(app, f + F_HEAD_QUAT, f + F_HEAD_POS, frameState.predictedDisplayTime, app.recenterRequested.exchange(false));
		env->SetFloatArrayRegion(frameArray, 0, F_COUNT, f);
		env->CallVoidMethod(app.activity, app.onFrame, frameArray);
		if(env->ExceptionCheck())
		{
			env->ExceptionDescribe();
			env->ExceptionClear();
		}

		int environment = app.screen.environment.load();
		float ambient = app.screen.ambient.load();
		bool withRoom = setPassthrough(app, environment == ENV_ROOM, ambient);

		// Images from an Android surface are otherwise upside down on the Quest.
		XrCompositionLayerImageLayoutFB layout = {XR_TYPE_COMPOSITION_LAYER_IMAGE_LAYOUT_FB};
		layout.flags = XR_COMPOSITION_LAYER_IMAGE_LAYOUT_VERTICAL_FLIP_BIT_FB;
		// The system sharpens the screen, which helps the stretched video image.
		XrCompositionLayerSettingsFB sharpen = {XR_TYPE_COMPOSITION_LAYER_SETTINGS_FB};
		sharpen.layerFlags = XR_COMPOSITION_LAYER_SETTINGS_QUALITY_SHARPENING_BIT_FB;
		void *chain = nullptr;
		if(app.hasImageLayout) { layout.next = chain; chain = &layout; }
		if(app.hasLayerSettings) { sharpen.next = chain; chain = &sharpen; }
		// Through GL the picture is already upright and has no padding rows: no flip.
		if(app.usingGl)
			chain = nullptr;
		XrCompositionLayerCylinderKHR cylinder = {XR_TYPE_COMPOSITION_LAYER_CYLINDER_KHR};
		cylinder.next = chain;
		cylinder.space = app.localSpace;
		cylinder.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
		cylinder.subImage.swapchain = app.usingGl ? app.gl.screenSwapchain : app.videoSwapchain;
		cylinder.subImage.imageRect.extent.width = app.videoWidth;
		cylinder.subImage.imageRect.extent.height = app.videoHeight;
		{
			// Rotate around the vertical axis first, then tilt.
			float sy = sinf(app.screen.yaw * 0.5f), cy = cosf(app.screen.yaw * 0.5f);
			float sx = sinf(app.screen.pitch * 0.5f), cx = cosf(app.screen.pitch * 0.5f);
			cylinder.pose.orientation.x = cy * sx;
			cylinder.pose.orientation.y = sy * cx;
			cylinder.pose.orientation.z = -sy * sx;
			cylinder.pose.orientation.w = cy * cx;
		}
		float distance = app.screen.radius.load();
		float viewAngle = app.screen.angle.load();
		float curve = app.screen.curve.load();
		float aspect = (float)app.videoWidth / (float)app.videoHeight;
		bool immersive = environment == ENV_IMMERSIVE && app.usingGl;
		if(immersive)
		{
			viewAngle = viewAngle * kImmersiveAngle > 2.4f ? 2.4f : viewAngle * kImmersiveAngle;
			aspect /= kImmersiveTaller;
		}
		bool flat = curve < 0.05f;
		if(!flat)
		{
			float radius, centralAngle;
			curvedScreen(distance, viewAngle, curve, radius, centralAngle);
			const float back[3] = {0.0f, 0.0f, radius - distance};
			cylinder.pose.position = offsetFromScreen(app, cylinder.pose.orientation, back);
			cylinder.radius = radius;
			cylinder.centralAngle = centralAngle;
		}
		else
			cylinder.pose.position = {app.screen.pos[0], app.screen.pos[1], app.screen.pos[2]};
		cylinder.pose.position.y += app.screen.height.load();
		cylinder.aspectRatio = aspect;

		// Flat screen: a plain rectangle at the given distance.
		XrCompositionLayerQuad flatScreen = {XR_TYPE_COMPOSITION_LAYER_QUAD};
		flatScreen.next = chain;
		flatScreen.space = app.localSpace;
		flatScreen.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
		flatScreen.subImage = cylinder.subImage;
		flatScreen.pose.orientation = cylinder.pose.orientation;
		{
			const float ahead[3] = {0.0f, 0.0f, -distance};
			flatScreen.pose.position = offsetFromScreen(app, cylinder.pose.orientation, ahead);
			flatScreen.pose.position.y += app.screen.height.load();
		}
		float halfAngle = viewAngle * 0.5f < 1.3f ? viewAngle * 0.5f : 1.3f;
		flatScreen.size.width = 2.0f * distance * tanf(halfAngle);
		flatScreen.size.height = flatScreen.size.width / aspect;
		const XrCompositionLayerBaseHeader *screenLayer = flat
			? (const XrCompositionLayerBaseHeader *)&flatScreen
			: (const XrCompositionLayerBaseHeader *)&cylinder;

		// Game glow: the blurred picture continued past the screen's edges, on a larger copy of
		// the screen's own shape right behind it, so the two line up exactly at the border.
		bool withGlow = (environment == ENV_GLOW || immersive) && app.usingGl && !app.glowFailed && ambient > 0.005f;
		float glowScaleY = immersive ? kImmersiveGlowY : kGlowScale;
		float glowScaleX = kGlowScale;
		XrCompositionLayerCylinderKHR glow = {XR_TYPE_COMPOSITION_LAYER_CYLINDER_KHR};
		glow.space = app.localSpace;
		glow.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
		glow.subImage.swapchain = app.gl.glowSwapchain;
		glow.subImage.imageRect.extent.width = app.gl.glowW;
		glow.subImage.imageRect.extent.height = app.gl.glowH;
		glow.pose = cylinder.pose;
		glow.radius = cylinder.radius;
		XrCompositionLayerQuad flatGlow = {XR_TYPE_COMPOSITION_LAYER_QUAD};
		flatGlow.space = app.localSpace;
		flatGlow.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
		flatGlow.subImage = glow.subImage;
		flatGlow.pose = flatScreen.pose;
		flatGlow.size.width = flatScreen.size.width * kGlowScale;
		flatGlow.size.height = flatScreen.size.height * glowScaleY;
		if(!flat)
		{
			float maxAngle = 2.0f * (float)M_PI * 0.95f;
			glow.centralAngle = cylinder.centralAngle * kGlowScale > maxAngle ? maxAngle : cylinder.centralAngle * kGlowScale;
			glowScaleX = glow.centralAngle / cylinder.centralAngle;
			float screenHeight = cylinder.radius * cylinder.centralAngle / aspect;
			glow.aspectRatio = cylinder.radius * glow.centralAngle / (screenHeight * glowScaleY);
		}
		const XrCompositionLayerBaseHeader *glowLayer = flat
			? (const XrCompositionLayerBaseHeader *)&flatGlow
			: (const XrCompositionLayerBaseHeader *)&glow;

		if(app.usingGl)
		{
			// Brightness setting 0..1 -> glow strength; the default 0.3 gives a clear but calm glow.
			float strength = ambient * 2.6f > 1.0f ? 1.0f : ambient * 2.6f;
			if(!renderVideoGl(app, env, withGlow, glowScaleX, glowScaleY, strength, immersive))
				withGlow = false;
			if(withGlow)
			{
				// The screen's softened border is blended over the glow.
				cylinder.layerFlags |= XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
				flatScreen.layerFlags |= XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
			}
		}

		// Real room behind everything, seen through the cameras.
		XrCompositionLayerPassthroughFB room = {XR_TYPE_COMPOSITION_LAYER_PASSTHROUGH_FB};
		room.flags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
		room.space = XR_NULL_HANDLE;
		room.layerHandle = app.passthroughLayer;

		// Skyline: panorama behind the screen, fixed in the room.
		XrCompositionLayerColorScaleBiasKHR dim = {XR_TYPE_COMPOSITION_LAYER_COLOR_SCALE_BIAS_KHR};
		dim.colorScale = {ambient, ambient, ambient, 1.0f};
		XrCompositionLayerEquirect2KHR surround = {XR_TYPE_COMPOSITION_LAYER_EQUIRECT2_KHR};
		surround.next = app.hasColorScale ? &dim : nullptr;
		surround.space = app.localSpace;
		surround.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
		surround.subImage.swapchain = app.envSwapchain;
		surround.subImage.imageRect.extent.width = app.envWidth;
		surround.subImage.imageRect.extent.height = app.envHeight;
		surround.pose.orientation.w = 1.0f;
		surround.radius = 0.0f;
		surround.centralHorizontalAngle = 2.0f * (float)M_PI;
		surround.upperVerticalAngle = (float)M_PI * 0.5f;
		surround.lowerVerticalAngle = -(float)M_PI * 0.5f;

		// Overlay: help below the screen, menu and messages in front of it.
		XrCompositionLayerQuad overlay = {XR_TYPE_COMPOSITION_LAYER_QUAD};
		overlay.layerFlags = XR_COMPOSITION_LAYER_BLEND_TEXTURE_SOURCE_ALPHA_BIT;
		overlay.space = app.localSpace;
		overlay.eyeVisibility = XR_EYE_VISIBILITY_BOTH;
		overlay.subImage.swapchain = app.overlaySwapchain;
		overlay.subImage.imageRect.extent.width = app.overlayWidth;
		overlay.subImage.imageRect.extent.height = app.overlayHeight;
		overlay.pose.orientation = cylinder.pose.orientation;
		{
			const float below[3] = {0.0f, -0.42f, -1.25f};
			const float center[3] = {0.0f, 0.0f, -1.1f};
			overlay.pose.position = offsetFromScreen(app, cylinder.pose.orientation,
				app.overlayPlacement == OVERLAY_CENTER ? center : below);
		}
		float meters = app.overlayMeters.load();
		overlay.size.width = meters;
		overlay.size.height = app.overlayWidth > 0 ? meters * (float)app.overlayHeight / (float)app.overlayWidth : 0.3f;

		const XrCompositionLayerBaseHeader *layers[3];
		uint32_t layerCount = 0;
		bool withSurround = !withRoom && environment == ENV_SKYLINE && app.envSwapchain != XR_NULL_HANDLE && ambient > 0.005f;
		if(withRoom)
			layers[layerCount++] = (const XrCompositionLayerBaseHeader *)&room;
		else if(withSurround)
			layers[layerCount++] = (const XrCompositionLayerBaseHeader *)&surround;
		else if(withGlow)
			layers[layerCount++] = glowLayer;
		layers[layerCount++] = screenLayer;
		if(app.overlaySwapchain != XR_NULL_HANDLE && app.overlayVisible)
			layers[layerCount++] = (const XrCompositionLayerBaseHeader *)&overlay;
		XrFrameEndInfo end = {XR_TYPE_FRAME_END_INFO};
		end.displayTime = frameState.predictedDisplayTime;
		end.environmentBlendMode = XR_ENVIRONMENT_BLEND_MODE_OPAQUE;
		end.layerCount = frameState.shouldRender ? layerCount : 0;
		end.layers = layers;
		XrResult endResult = xrEndFrame(app.session, &end);
		if(XR_FAILED(endResult) && (withSurround || withRoom || withGlow))
		{
			// The headset rejects one of the optional layers. Without a valid frame the system only shows
			// its loading circle, so turn the surroundings off and continue with the plain screen.
			LOGE("xrEndFrame with surroundings failed: %d. Turning the surroundings off.", (int)endResult);
			if(withSurround)
			{
				xrDestroySwapchain(app.envSwapchain);
				app.envSwapchain = XR_NULL_HANDLE;
			}
			if(withRoom)
			{
				destroyPassthrough(app);
				app.hasPassthrough = false;
			}
			if(withGlow)
				app.glowFailed = true;
			const XrCompositionLayerBaseHeader *plain[] = {screenLayer};
			end.layerCount = frameState.shouldRender ? 1 : 0;
			end.layers = plain;
			endResult = xrEndFrame(app.session, &end);
		}
		if(XR_FAILED(endResult))
		{
			static int reported = 0;
			if(reported++ < 5)
				LOGE("xrEndFrame failed: %d", (int)endResult);
		}
	}

	if(app.session != XR_NULL_HANDLE)
		destroyPassthrough(app);
	if(app.envSwapchain != XR_NULL_HANDLE)
		xrDestroySwapchain(app.envSwapchain);
	if(app.overlaySwapchain != XR_NULL_HANDLE)
		xrDestroySwapchain(app.overlaySwapchain);
	destroyVideoSwapchain(app, env);
	if(app.session != XR_NULL_HANDLE)
		xrDestroySession(app.session);
	if(app.instance != XR_NULL_HANDLE)
		xrDestroyInstance(app.instance);
	shutdownEgl(app);

	callVoid(env, app.activity, app.onExit);
	env->DeleteGlobalRef(frameArray);
	app.vm->DetachCurrentThread();
}

} // namespace

extern "C" {

static void takeImage(JNIEnv *env, jobject buffer, jint w, jint h, std::vector<uint8_t> &pixels, int &outW, int &outH)
{
	if(!buffer || w <= 0 || h <= 0)
		return;
	const uint8_t *data = (const uint8_t *)env->GetDirectBufferAddress(buffer);
	jlong size = env->GetDirectBufferCapacity(buffer);
	if(!data || size < (jlong)w * h * 4)
		return;
	pixels.assign(data, data + (size_t)w * h * 4);
	outW = w;
	outH = h;
}

static bool validVideoSize(jint w, jint h)
{
	return w >= 320 && h >= 180 && w <= 4096 && h <= 4096;
}

JNIEXPORT void JNICALL Java_com_metallic_chiaki_vr_XrBridge_nativeStart(JNIEnv *env, jobject, jobject activity,
	jobject environment, jint envWidth, jint envHeight, jint videoWidth, jint videoHeight, jboolean useGl)
{
	std::lock_guard<std::mutex> lock(g_appLock);
	if(g_app)
		return;
	App *app = new App();
	app->wantGl = useGl;
	takeImage(env, environment, envWidth, envHeight, app->envPixels, app->envWidth, app->envHeight);
	if(validVideoSize(videoWidth, videoHeight))
	{
		app->wantedVideoWidth = videoWidth;
		app->wantedVideoHeight = videoHeight;
	}
	env->GetJavaVM(&app->vm);
	app->activity = env->NewGlobalRef(activity);
	jclass cls = env->GetObjectClass(activity);
	app->onFrame = env->GetMethodID(cls, "onXrFrame", "([F)V");
	app->onSurface = env->GetMethodID(cls, "onXrSurface", "(Landroid/view/Surface;)V");
	app->onExit = env->GetMethodID(cls, "onXrExit", "()V");
	env->DeleteLocalRef(cls);
	g_app = app;
	app->thread = std::thread(threadMain, app);
}

JNIEXPORT void JNICALL Java_com_metallic_chiaki_vr_XrBridge_nativeStop(JNIEnv *env, jobject)
{
	App *app;
	{
		// Unpublish first, so no setter can reach the App any more. The lock is not held
		// while joining, because the XR thread itself calls setters until it ends.
		std::lock_guard<std::mutex> lock(g_appLock);
		app = g_app;
		g_app = nullptr;
	}
	if(!app)
		return;
	app->stopRequested = true;
	if(app->thread.joinable())
		app->thread.join();
	env->DeleteGlobalRef(app->activity);
	delete app;
}

/**
 * New video size, or a switch between the direct surface and the GL path (needed for the glow).
 * The decoder must already be detached from the old surface. onXrSurface delivers the new one.
 */
JNIEXPORT void JNICALL Java_com_metallic_chiaki_vr_XrBridge_nativeSetVideoOutput(JNIEnv *, jobject, jint width, jint height, jboolean useGl)
{
	std::lock_guard<std::mutex> lock(g_appLock);
	if(!g_app || !validVideoSize(width, height))
		return;
	g_app->wantGl = useGl;
	g_app->wantedVideoWidth = width;
	g_app->wantedVideoHeight = height;
	g_app->rebuildVideo = true;
}

/** New picture for the overlay panel (RGBA, top row first). Shows it at once. */
JNIEXPORT void JNICALL Java_com_metallic_chiaki_vr_XrBridge_nativeSetOverlay(JNIEnv *env, jobject, jobject buffer,
	jint width, jint height, jint placement, jfloat meters)
{
	std::lock_guard<std::mutex> lock(g_appLock);
	App *app = g_app;
	if(!app)
		return;
	std::vector<uint8_t> pixels;
	int w = 0, h = 0;
	takeImage(env, buffer, width, height, pixels, w, h);
	if(pixels.empty())
		return;
	{
		std::lock_guard<std::mutex> overlayLock(app->overlayLock);
		app->overlayPending.swap(pixels);
		app->overlayPendingWidth = w;
		app->overlayPendingHeight = h;
		app->overlayDirty = true;
	}
	app->overlayPlacement = placement;
	app->overlayMeters = meters > 0.1f ? meters : 1.0f;
	app->overlayVisible = true;
}

JNIEXPORT void JNICALL Java_com_metallic_chiaki_vr_XrBridge_nativeHideOverlay(JNIEnv *, jobject)
{
	std::lock_guard<std::mutex> lock(g_appLock);
	if(g_app)
		g_app->overlayVisible = false;
}

JNIEXPORT void JNICALL Java_com_metallic_chiaki_vr_XrBridge_nativeHaptic(JNIEnv *, jobject, jint hand, jfloat amplitude, jint durationMs)
{
	std::lock_guard<std::mutex> lock(g_appLock);
	App *app = g_app;
	if(!app || hand < 0 || hand > 1)
		return;
	app->haptic.amplitude[hand] = amplitude;
	app->haptic.durationMs[hand] = durationMs;
	app->haptic.pending[hand] = true;
}

JNIEXPORT void JNICALL Java_com_metallic_chiaki_vr_XrBridge_nativeRecenter(JNIEnv *, jobject)
{
	std::lock_guard<std::mutex> lock(g_appLock);
	if(g_app)
		g_app->recenterRequested = true;
}

JNIEXPORT void JNICALL Java_com_metallic_chiaki_vr_XrBridge_nativeSetFollow(JNIEnv *, jobject, jboolean follow, jfloat tau)
{
	std::lock_guard<std::mutex> lock(g_appLock);
	if(!g_app)
		return;
	g_app->screen.follow = follow;
	g_app->screen.followTau = tau;
	// On switching, place it cleanly in front of the head once.
	g_app->recenterRequested = true;
}

/** mode: 0 dark, 1 skyline, 2 real room, 3 game glow. brightness: how bright the skyline or the room is, 0 to 1. */
JNIEXPORT void JNICALL Java_com_metallic_chiaki_vr_XrBridge_nativeSetEnvironment(JNIEnv *, jobject, jint mode, jfloat brightness)
{
	std::lock_guard<std::mutex> lock(g_appLock);
	if(!g_app)
		return;
	g_app->screen.environment = (mode >= ENV_DARK && mode <= ENV_IMMERSIVE) ? (int)mode : ENV_DARK;
	g_app->screen.ambient = brightness < 0.0f ? 0.0f : (brightness > 1.0f ? 1.0f : brightness);
}

JNIEXPORT void JNICALL Java_com_metallic_chiaki_vr_XrBridge_nativeSetScreen(JNIEnv *, jobject, jfloat radius, jfloat angle, jfloat height, jfloat curve)
{
	std::lock_guard<std::mutex> lock(g_appLock);
	if(!g_app)
		return;
	g_app->screen.radius = radius;
	g_app->screen.angle = angle;
	g_app->screen.height = height;
	g_app->screen.curve = curve < 0.0f ? 0.0f : (curve > 1.0f ? 1.0f : curve);
}

}

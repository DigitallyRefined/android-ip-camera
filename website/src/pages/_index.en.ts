import {translate} from '@docusaurus/Translate';
import type {IconName} from '@site/src/components/Icons';

export type HomeFeature = {
  id: string;
  icon: IconName;
  title: string;
  description: string;
  href: string;
  linkLabel: string;
};

export type HomeProtocol = {
  icon: IconName;
  label: string;
};

/**
 * English source strings for the home page.
 *
 * Translations live in `i18n/<locale>/code.json`. The English message passed
 * to translate() is used automatically when a locale has no translation for an
 * id, so English is always the fallback.
 */
export const homeContent = {
  meta: {
    description: translate({
      id: 'home.meta.description',
      message:
        'Turn your Android device into a remote security camera with a built-in web server, RTSP, ONVIF, motion recording and optional remote access.',
      description: 'The home page meta description used for search engines',
    }),
  },
  hero: {
    iconAlt: translate({
      id: 'home.hero.iconAlt',
      message: 'Android IP Camera app icon',
      description: 'Alt text for the app icon in the hero section',
    }),
    eyebrow: translate({
      id: 'home.hero.eyebrow',
      message: 'Open source · Android · Self-hosted',
    }),
    titleLine1: translate({
      id: 'home.hero.titleLine1',
      message: 'Your phone,',
      description: 'First line of the main home page heading',
    }),
    titleLine2: translate({
      id: 'home.hero.titleLine2',
      message: 'as an IP camera.',
      description: 'Second line of the main home page heading',
    }),
    subtitle: translate({
      id: 'home.hero.subtitle',
      message:
        'Turn any Android device into a remote security camera with a built-in web server, RTSP and ONVIF support, motion recording and optional remote access.',
    }),
    getStarted: translate({
      id: 'home.hero.getStarted',
      message: 'Get started',
    }),
    download: translate({
      id: 'home.hero.download',
      message: 'Download',
    }),
    fdroid: translate({
      id: 'home.hero.fdroid',
      message: 'F-Droid',
    }),
    checks: {
      noAccount: translate({
        id: 'home.hero.checks.noAccount',
        message: 'No account',
      }),
      localVideo: translate({
        id: 'home.hero.checks.localVideo',
        message: 'Video stays on your network',
      }),
      reproducibleBuilds: translate({
        id: 'home.hero.checks.reproducibleBuilds',
        message: 'Reproducible builds',
      }),
    },
    live: translate({
      id: 'home.hero.live',
      message: 'Live',
    }),
    screenshotAlt: translate({
      id: 'home.hero.screenshotAlt',
      message: 'Android IP Camera live stream and browser controls',
      description: 'Alt text for the browser screenshot in the hero section',
    }),
    badge: {
      title: translate({
        id: 'home.hero.badge.title',
        message: 'Secure by default',
      }),
      tls: translate({
        id: 'home.hero.badge.tls',
        message: 'TLS password protected:',
      }),
      streams: translate({
        id: 'home.hero.badge.streams',
        message: 'Web · RTSP · ONVIF streams',
      }),
    },
  },
  protocols: {
    ariaLabel: translate({
      id: 'home.protocols.ariaLabel',
      message: 'Supported protocols',
      description: 'Accessible label for the supported protocols strip',
    }),
    items: [
      {
        icon: 'camera',
        label: translate({
          id: 'home.protocols.mjpegH264',
          message: 'MJPEG + H.264',
        }),
      },
      {
        icon: 'broadcast',
        label: translate({
          id: 'home.protocols.rtsp',
          message: 'RTSP / RTSPS',
        }),
      },
      {
        icon: 'motion',
        label: translate({
          id: 'home.protocols.onvif',
          message: 'ONVIF Profile S',
        }),
      },
      {
        icon: 'globe',
        label: translate({
          id: 'home.protocols.openTunnel',
          message: 'OpenTunnel ready',
        }),
      },
    ] satisfies HomeProtocol[],
  },
  features: {
    eyebrow: translate({
      id: 'home.features.eyebrow',
      message: 'Everything in one app',
    }),
    heading: translate({
      id: 'home.features.heading',
      message: 'A complete camera stack in your pocket',
    }),
    lead: translate({
      id: 'home.features.lead',
      message:
        'Streaming, recording, integrations and remote access run on the phone. Nothing is uploaded to a cloud service unless you choose to enable it.',
    }),
    items: [
      {
        id: 'browser',
        icon: 'camera',
        title: translate({
          id: 'home.features.browser.title',
          message: 'Live in any browser',
        }),
        description: translate({
          id: 'home.features.browser.description',
          message:
            'The phone runs its own web server. Watch H.264/MJPEG in any browser, listen to live audio and use push-to-talk - no viewer app required.',
        }),
        href: '/docs/getting-started#features',
        linkLabel: translate({
          id: 'home.features.browser.linkLabel',
          message: 'See the feature list',
        }),
      },
      {
        id: 'rtsp',
        icon: 'broadcast',
        title: translate({
          id: 'home.features.rtsp.title',
          message: 'RTSP & ONVIF',
        }),
        description: translate({
          id: 'home.features.rtsp.description',
          message:
            'Serve a standards-based H.264/AAC stream and ONVIF camera profiles to Frigate, UniFi Protect, Home Assistant and NVRs.',
        }),
        href: '/docs/remote-access',
        linkLabel: translate({
          id: 'home.features.rtsp.linkLabel',
          message: 'Streaming options',
        }),
      },
      {
        id: 'motion',
        icon: 'motion',
        title: translate({
          id: 'home.features.motion.title',
          message: 'Motion detection',
        }),
        description: translate({
          id: 'home.features.motion.description',
          message:
            'On-demand or always-on camera, automatic motion clips or continuous recording, with SD card storage and automatic cleanup of old footage.',
        }),
        href: '/docs/server-api',
        linkLabel: translate({
          id: 'home.features.motion.linkLabel',
          message: 'Recording API',
        }),
      },
      {
        id: 'controls',
        icon: 'sliders',
        title: translate({
          id: 'home.features.controls.title',
          message: 'Remote controls',
        }),
        description: translate({
          id: 'home.features.controls.description',
          message:
            'Zoom, rotate, crop, switch lenses, toggle the torch and tune resolution, exposure, contrast and frame rate from the web UI or HTTP API.',
        }),
        href: '/docs/server-api',
        linkLabel: translate({
          id: 'home.features.controls.linkLabel',
          message: 'Control reference',
        }),
      },
      {
        id: 'security',
        icon: 'shield',
        title: translate({
          id: 'home.features.security.title',
          message: 'Encrypted & authenticated',
        }),
        description: translate({
          id: 'home.features.security.description',
          message:
            'Username and password protection, plus automatic or custom TLS shared by the web, RTSP and ONVIF endpoints.',
        }),
        href: '/docs/tls-certificates',
        linkLabel: translate({
          id: 'home.features.security.linkLabel',
          message: 'TLS setup',
        }),
      },
      {
        id: 'remoteAccess',
        icon: 'globe',
        title: translate({
          id: 'home.features.remoteAccess.title',
          message: 'Remote access',
        }),
        description: translate({
          id: 'home.features.remoteAccess.description',
          message:
            'Optionally publish the camera through a hosted or self-hosted OpenTunnel server, without opening a port on your router.',
        }),
        href: '/docs/remote-access',
        linkLabel: translate({
          id: 'home.features.remoteAccess.linkLabel',
          message: 'How OpenTunnel works',
        }),
      },
    ] satisfies HomeFeature[],
  },
  showcase: {
    watch: {
      eyebrow: translate({
        id: 'home.showcase.watch.eyebrow',
        message: 'Watch from anywhere',
      }),
      heading: translate({
        id: 'home.showcase.watch.heading',
        message: 'Any browser. Any screen.',
      }),
      body: translate({
        id: 'home.showcase.watch.body',
        message:
          'The camera serves a responsive control panel and a live MJPEG or H.264 stream directly from the phone. Watch it on a laptop, tablet or TV, or point your existing NVR at the RTSP endpoint.',
      }),
      checks: {
        preview: translate({
          id: 'home.showcase.watch.checks.preview',
          message: 'Live preview, snapshots and recordings in one page',
        }),
        audio: translate({
          id: 'home.showcase.watch.checks.audio',
          message: 'Push-to-talk, audio and torch controls',
        }),
        integrations: translate({
          id: 'home.showcase.watch.checks.integrations',
          message:
            'Works with Frigate, Home Assistant, UniFi Protect and mpv',
        }),
      },
      linkLabel: translate({
        id: 'home.showcase.watch.linkLabel',
        message: 'Explore the documentation',
      }),
      screenshotAlt: translate({
        id: 'home.showcase.watch.screenshotAlt',
        message: 'Android IP Camera live preview on a phone',
        description: 'Alt text for the phone screenshot',
      }),
    },
    control: {
      eyebrow: translate({
        id: 'home.showcase.control.eyebrow',
        message: 'Full remote control',
      }),
      heading: translate({
        id: 'home.showcase.control.heading',
        message: 'Tune the shot without touching the phone.',
      }),
      body: translate({
        id: 'home.showcase.control.body',
        message:
          'Switch between the main and selfie camera, crop the live image, adjust zoom and exposure, rotate or mirror the stream and record a clip - all from the browser.',
      }),
      checks: {
        resolution: translate({
          id: 'home.showcase.control.checks.resolution',
          message: 'Resolution, frame rate and bitrate controls',
        }),
        nightMode: translate({
          id: 'home.showcase.control.checks.nightMode',
          message:
            'Night-sight and automatic night mode on supported cameras',
        }),
        tls: translate({
          id: 'home.showcase.control.checks.tls',
          message: 'Automatic or custom TLS for HTTPS, RTSPS and ONVIF',
        }),
      },
      linkLabel: translate({
        id: 'home.showcase.control.linkLabel',
        message: 'View the control reference',
      }),
      screenshotAlt: translate({
        id: 'home.showcase.control.screenshotAlt',
        message:
          'Android IP Camera web control panel on a desktop browser',
        description: 'Alt text for the desktop screenshot',
      }),
    },
  },
  warning: {
    heading: translate({
      id: 'home.warning.heading',
      message: 'Built for 24/7',
    }),
    body: translate({
      id: 'home.warning.body',
      message:
        'Leaving a phone plugged in at 100% for months can damage the battery. Use the 80% charge limit where available, keep an eye on temperature and use the automatic pause at a battery temperature threshold (45 °C by default). The documentation covers background operation and automatic updates.',
    }),
    linkLabel: translate({
      id: 'home.warning.linkLabel',
      message: 'Read the warning',
    }),
  },
  finalCta: {
    heading: translate({
      id: 'home.finalCta.heading',
      message: 'Ready to put an old phone to work?',
    }),
    body: translate({
      id: 'home.finalCta.body',
      message:
        'Install Android IP Camera from F-Droid, Obtainium or GitHub Releases, then open the address shown on the phone in your browser.',
    }),
    installGuide: translate({
      id: 'home.finalCta.installGuide',
      message: 'Installation guide',
    }),
    viewOnGitHub: translate({
      id: 'home.finalCta.viewOnGitHub',
      message: 'View on GitHub',
    }),
  },
} as const;

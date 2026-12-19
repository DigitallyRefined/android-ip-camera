import type {ReactNode} from 'react';
import clsx from 'clsx';
import Link from '@docusaurus/Link';
import useBaseUrl from '@docusaurus/useBaseUrl';
import Layout from '@theme/Layout';
import Heading from '@theme/Heading';
import {Icon} from '@site/src/components/Icons';
import {homeContent} from './_index.en';
import styles from './index.module.css';

const repoUrl = 'https://github.com/DigitallyRefined/android-ip-camera';
const latestReleaseUrl = `${repoUrl}/releases/latest`;
const fDroidUrl =
  'https://f-droid.org/en/packages/com.github.digitallyrefined.androidipcamera/';

function Hero(): ReactNode {
  const {hero} = homeContent;

  return (
    <header className={styles.hero}>
      <div className={styles.heroGrid} aria-hidden="true" />
      <div className={styles.heroGlowPrimary} aria-hidden="true" />
      <div className={styles.heroGlowAccent} aria-hidden="true" />
      <div className={clsx('container', styles.heroInner)}>
        <div className={styles.heroCopy}>
          <img
            className={styles.heroLogo}
            src={useBaseUrl('/icon.png')}
            alt={hero.iconAlt}
            width={84}
            height={84}
          />
          <p className={styles.heroEyebrow}>{hero.eyebrow}</p>
          <Heading as="h1" className={styles.heroTitle}>
            {hero.titleLine1}
            <br />
            <span className={styles.heroTitleAccent}>{hero.titleLine2}</span>
          </Heading>
          <p className={styles.heroSubtitle}>{hero.subtitle}</p>
          <div className={styles.heroActions}>
            <Link
              className={clsx('button button--primary button--lg', styles.ctaButton)}
              to="/docs/getting-started">
              {hero.getStarted}
            </Link>
            <Link
              className={clsx('button button--lg', styles.secondaryButton)}
              href={latestReleaseUrl}>
              {hero.download}
            </Link>
            <Link
              className={clsx('button button--lg', styles.ghostButton)}
              href={fDroidUrl}>
              {hero.fdroid}
            </Link>
          </div>
          <ul className={styles.heroChecks}>
            <li>
              <Icon name="check" />
              {hero.checks.noAccount}
            </li>
            <li>
              <Icon name="check" />
              {hero.checks.localVideo}
            </li>
            <li>
              <Icon name="check" />
              {hero.checks.reproducibleBuilds}
            </li>
          </ul>
        </div>
        <div className={styles.heroVisual}>
          <div className={styles.browserFrame}>
            <div className={styles.browserBar}>
              <span className={styles.browserDot} />
              <span className={styles.browserDot} />
              <span className={styles.browserDot} />
              <span className={styles.browserAddress}>
                https://phone.local:4444
              </span>
              <span className={styles.liveBadge}>
                <span className={styles.liveDot} />
                {hero.live}
              </span>
            </div>
            <img
              className={styles.heroScreenshot}
              src={useBaseUrl('/screenshot.webp')}
              alt={hero.screenshotAlt}
              width={2125}
              height={1169}
              loading="eager"
            />
          </div>
          <div className={styles.heroBadge}>
            <Icon name="shield" />
            <div>
              <strong>{hero.badge.title}</strong>
              <span>{hero.badge.tls}</span>
              <span>{hero.badge.streams}</span>
            </div>
          </div>
        </div>
      </div>
    </header>
  );
}

function ProtocolStrip(): ReactNode {
  const {protocols} = homeContent;

  return (
    <section className={styles.protocolStrip} aria-label={protocols.ariaLabel}>
      <div className={clsx('container', styles.protocolInner)}>
        {protocols.items.map((protocol) => (
          <div className={styles.protocolItem} key={protocol.icon}>
            <Icon name={protocol.icon} />
            <span>{protocol.label}</span>
          </div>
        ))}
      </div>
    </section>
  );
}

function Features(): ReactNode {
  const {features} = homeContent;

  return (
    <section className={styles.featuresSection}>
      <div className="container">
        <div className={styles.sectionHeading}>
          <p className={styles.eyebrow}>{features.eyebrow}</p>
          <Heading as="h2">{features.heading}</Heading>
          <p className={styles.sectionLead}>{features.lead}</p>
        </div>
        <div className={styles.featureGrid}>
          {features.items.map((feature) => (
            <Link
              className={styles.featureCard}
              to={feature.href}
              key={feature.id}>
              <span className={styles.featureIcon}>
                <Icon name={feature.icon} />
              </span>
              <Heading as="h3">{feature.title}</Heading>
              <p>{feature.description}</p>
              <span className={styles.featureLink}>
                {feature.linkLabel} →
              </span>
            </Link>
          ))}
        </div>
      </div>
    </section>
  );
}

function Showcase(): ReactNode {
  const {watch, control} = homeContent.showcase;

  return (
    <section className={styles.showcaseSection}>
      <div className="container">
        <div className={styles.showcaseRow}>
          <div className={styles.showcaseCopy}>
            <p className={styles.eyebrow}>{watch.eyebrow}</p>
            <Heading as="h2">{watch.heading}</Heading>
            <p>{watch.body}</p>
            <ul className={styles.checkList}>
              <li>
                <Icon name="check" />
                {watch.checks.preview}
              </li>
              <li>
                <Icon name="check" />
                {watch.checks.audio}
              </li>
              <li>
                <Icon name="check" />
                {watch.checks.integrations}
              </li>
            </ul>
            <Link className="button button--primary" to="/docs/getting-started">
              {watch.linkLabel}
            </Link>
          </div>
          <div className={styles.phoneStage}>
            <div className={styles.phoneFrame}>
              <img
                className={styles.phoneScreenshot}
                src={useBaseUrl('/phoneScreenshots/1.png')}
                alt={watch.screenshotAlt}
                width={540}
                height={1200}
                loading="lazy"
              />
            </div>
          </div>
        </div>

        <div className={clsx(styles.showcaseRow, styles.showcaseRowReverse)}>
          <div className={styles.desktopStage}>
            <div className={styles.desktopFrame}>
              <img
                className={styles.desktopScreenshot}
                src={useBaseUrl('/phoneScreenshots/3.png')}
                alt={control.screenshotAlt}
                width={1045}
                height={1169}
                loading="lazy"
              />
            </div>
          </div>
          <div className={styles.showcaseCopy}>
            <p className={styles.eyebrow}>{control.eyebrow}</p>
            <Heading as="h2">{control.heading}</Heading>
            <p>{control.body}</p>
            <ul className={styles.checkList}>
              <li>
                <Icon name="check" />
                {control.checks.resolution}
              </li>
              <li>
                <Icon name="check" />
                {control.checks.nightMode}
              </li>
              <li>
                <Icon name="check" />
                {control.checks.tls}
              </li>
            </ul>
            <Link className="button button--primary" to="/docs/server-api">
              {control.linkLabel}
            </Link>
          </div>
        </div>
      </div>
    </section>
  );
}

function WarningCallout(): ReactNode {
  const {warning} = homeContent;

  return (
    <section className={styles.calloutSection}>
      <div className={clsx('container', styles.callout)}>
        <span className={styles.calloutIcon}>
          <Icon name="battery" />
        </span>
        <div className={styles.calloutCopy}>
          <Heading as="h2">{warning.heading}</Heading>
          <p>{warning.body}</p>
        </div>
        <Link className="button button--secondary" to="/docs/getting-started#warning">
          {warning.linkLabel}
        </Link>
      </div>
    </section>
  );
}

function FinalCta(): ReactNode {
  const {finalCta} = homeContent;

  return (
    <section className={styles.finalCta}>
      <div className={styles.finalCtaGlow} aria-hidden="true" />
      <div className={clsx('container', styles.finalCtaInner)}>
        <img
          src={useBaseUrl('/icon.png')}
          alt=""
          width={56}
          height={56}
          className={styles.finalCtaLogo}
        />
        <Heading as="h2">{finalCta.heading}</Heading>
        <p>{finalCta.body}</p>
        <div className={styles.finalCtaActions}>
          <Link
            className={clsx('button button--primary button--lg', styles.ctaButton)}
            to="/docs/getting-started#install">
            {finalCta.installGuide}
          </Link>
          <Link
            className={clsx('button button--lg', styles.secondaryButton)}
            href={repoUrl}>
            {finalCta.viewOnGitHub}
          </Link>
        </div>
      </div>
    </section>
  );
}

export default function Home(): ReactNode {
  return (
    <Layout description={homeContent.meta.description}>
      <Hero />
      <main>
        <ProtocolStrip />
        <Features />
        <Showcase />
        <WarningCallout />
        <FinalCta />
      </main>
    </Layout>
  );
}

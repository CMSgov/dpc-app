/*global console*/
/* eslint no-console: "off" */

import { check } from 'k6';
import http from 'k6/http';
import { parseHTML } from 'k6/html';
import { URL } from 'https://jslib.k6.io/url/1.0.0/index.js';

// Expected authorize-request shape per CSP, derived from config/csp.yml and
// the manual verification scripts in scripts/csp_test_scripts.
const csps = {
  // sandbox will need to be added here once the new portal is deployed there
  clear: {
    envs: ['local', 'dev', 'test', 'sandbox', 'prod'],
    authorizePath: '/integrations/oauth2/auth',
    scope: 'openid',
  },
  id_me: {
    envs: ['local', 'dev', 'test', 'sandbox','prod'],
    authorizePath: '/oauth/authorize',
    scope: 'openid http://idmanagement.gov/ns/assurance/ial/2/aal/2/cms-dpc',
  },
  login_dot_gov: {
    // Login.gov is not checked in prod yet; add 'prod' here once it's rolled out.
    envs: ['local', 'dev', 'test', 'sandbox',],
    authorizePath: '/openid_connect/authorize',
    scope: 'openid email all_emails profile social_security_number',
    acrValues: 'urn:acr.login.gov:verified-facial-match-required',
  },
};

const expectedCallbackHosts = {
  local: 'http://localhost:3100',
  dev: 'https://portal.dev.dpc.cmscloud.local',
  test: 'https://portal.test.dpc.cmscloud.local',
  sandbox: 'https://portal.sandbox.dpc.cmscloud.local',
  prod: 'https://portal.dpc.cms.gov',
};

export function checkCspAuthWorkflow(data) {
  const provider = Object.keys(csps)[data.idx];
  const expected = csps[provider];

  if (!expected.envs.includes(__ENV.ENVIRONMENT)) {
    console.log(`${provider} auth not checked in ${__ENV.ENVIRONMENT} environment`);
    return;
  }

  const host = portalHost();
  const signInUrl = `${host}/users/sign_in`;

  // Step 1: load sign-in page, pull the CSRF token from this provider's button_to form
  const signInResponse = http.get(signInUrl);
  const doc = parseHTML(signInResponse.body);
  const authenticityToken = doc
    .find(`form[action*="auth/${provider}"] input[name=authenticity_token]`)
    .attr('value');

  const checkSignIn = check(signInResponse, {
    [`${provider}: sign in page returns 200`]: res => res.status === 200,
    [`${provider}: sign in page has ${provider} form`]: () => !!authenticityToken,
  });

  if (!checkSignIn) {
    console.error(signInResponse.status, signInResponse.body);
    return;
  }

  // Step 2: begin the omniauth request phase; portal should 302 to the CSP
  const authorizeResponse = http.post(
    `${host}/auth/${provider}`,
    { authenticity_token: authenticityToken },
    { redirects: 0 }
  );
  const location = authorizeResponse.headers['Location'];

  const checkRedirect = check(authorizeResponse, {
    [`${provider}: authorize returns 302`]: res => res.status === 302,
    [`${provider}: has location header`]: () => !!location,
  });

  if (!checkRedirect) {
    console.error(authorizeResponse.status, authorizeResponse.body);
    return;
  }

  // Step 3: validate the redirect encodes the env's CSP configuration
  const url = new URL(location);
  const params = url.searchParams;

  const checks = {
    [`${provider}: redirects to https`]: () => url.protocol === 'https:',
    [`${provider}: redirects to authorize endpoint`]: () => url.pathname === expected.authorizePath,
    [`${provider}: response_type is code`]: () => params.get('response_type') === 'code',
    [`${provider}: client_id present`]: () => !!params.get('client_id'),
    [`${provider}: state present`]: () => !!params.get('state'),
    [`${provider}: redirect_uri is portal callback`]: () => params.get('redirect_uri') ===
      `${expectedCallbackHosts[__ENV.ENVIRONMENT]}/auth/${provider}/callback`,
  };

  if (expected.scope) {
    checks[`${provider}: scope matches`] = () => params.get('scope') === expected.scope;
  }

  if (expected.acrValues) {
    checks[`${provider}: acr_values requires facial match`] = () =>
      params.get('acr_values') === expected.acrValues;
  }

  if (!check(authorizeResponse, checks)) {
    console.error("One or more checks failed for the authorize redirect response.");
    return;
  }

  // Step4: follow the redirect into the CSP. A correctly configured request ends on the
  // CSP's own login page (200). A rejected client config bounces back to our callback with
  // error=, which would otherwise end as a 200 on our own failure page. So this checks the final
  // URL as well as the status.
  
  // CLEAR returns 403 for k6's default User-Agent (k6/x.y.z).
  // Send a header with a custom User-Agent and Accept header on requests to third-party CSPs.
  const cspResponse = http.get(location, {
    headers: {
      'User-Agent': 'DPC-smoke-test/1.0',
      'Accept': 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8',
    },
  });

  const finalUrl = cspResponse.url || '';

  check(cspResponse, {
    [`${provider}: CSP serves its login page`]: res => res.status === 200,
    [`${provider}: CSP did not bounce back to portal`]: () =>
      !finalUrl.startsWith(expectedCallbackHosts[__ENV.ENVIRONMENT]) && !finalUrl.includes('error='),
  });
}

function portalHost() {
  if (__ENV.ENVIRONMENT === 'local') {
    return 'http://host.docker.internal:3100';
  }

  if (__ENV.ENVIRONMENT === 'prod') {
    return 'https://portal.dpc.cms.gov';
  }

  return `https://portal.${__ENV.ENVIRONMENT}.dpc.cmscloud.local`;
}
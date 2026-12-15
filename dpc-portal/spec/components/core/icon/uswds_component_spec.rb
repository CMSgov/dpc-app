# frozen_string_literal: true

require 'rails_helper'

RSpec.describe Core::Icon::UswdsComponent, type: :component do
  context 'when only icon is specified' do
    it 'should only have icon and icon class' do
      render_inline(described_class.new('lock'))

      expect(page).to have_css('.usa-icon')
      expect(page).to have_css('svg[aria-hidden="true"]')
      expect(page).to have_css('svg use[xlink\:href$="svg#lock"]')
    end
  end

  context 'when invalid icon size is specified' do
    it 'should not have icon size class' do
      render_inline(described_class.new('close', size: 1))


      expect(page).not_to have_css('.usa-icon--size-1')
      expect(page).to have_css('.usa-icon')
      expect(page).to have_css('svg[aria-hidden="true"]')
      expect(page).to have_css('svg use[xlink\:href$="svg#close"]')
    end
  end

  context 'when valid icon size is specified' do
    it 'should have icon size class' do
      render_inline(described_class.new('launch', size: 3))

      expect(page).to have_css('.usa-icon--size-3')
      expect(page).to have_css('.usa-icon')
      expect(page).to have_css('svg[aria-hidden="true"]')
      expect(page).to have_css('svg use[xlink\:href$="svg#launch"]')
    end
  end

  context 'when custom classes specified' do
    it 'should add extra classes' do
      render_inline(described_class.new('lock', additional_classes: %w[foo bar]))
 
      expect(page).to have_css('.foo')
      expect(page).to have_css('.bar')
      expect(page).to have_css('.usa-icon')
      expect(page).to have_css('svg[aria-hidden="true"]')
      expect(page).to have_css('svg use[xlink\:href$="svg#lock"]')
    end
  end
end

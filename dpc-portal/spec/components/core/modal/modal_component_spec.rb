# frozen_string_literal: true

require 'rails_helper'

RSpec.describe Core::Modal::ModalComponent, type: :component do
  include ComponentSupport

  let(:heading) { 'Do thing?' }
  let(:description) { 'This action will do something.' }
  let(:yes_action) { 'Yes, do thing' }
  let(:no_message) { 'No, go back' }
  let(:modal_id) { 'verify-modal' }

  let(:component) do
    described_class.new(heading,
                        description,
                        "<a href=\"#\">#{yes_action}</a>",
                        no_message,
                        modal_id)
  end

  it 'should have h2 element with specified text' do
    render_inline(component)

    expect(page).to have_selector('h2', text: heading)
  end

  it 'should have description of the action' do
    render_inline(component)

    expect(page).to have_selector('p', text: description)
  end

  it 'should have link for yes action' do
    render_inline(component)

    expect(page).to have_link(yes_action)
  end

  it 'should have option to go back' do
    render_inline(component)

    expect(page).to have_button(no_message)
  end

  it 'should have modal ids' do
    render_inline(component)

    expect(page).to have_css("##{modal_id}")
    expect(page).to have_css("##{modal_id}-heading")
    expect(page).to have_css("##{modal_id}-description")
  end

  it 'should have plain text for yes action' do
    render_inline(described_class.new(heading,
                                      description,
                                      yes_action,
                                      no_message,
                                      modal_id))

    expect(page).not_to have_link(yes_action)
    expect(page).to have_text(yes_action)
  end
end

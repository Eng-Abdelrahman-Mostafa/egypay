package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonEncodable;

/** The payer. Mutable, with fluent setters; blank names, email and phone are empty strings. */
public final class Customer implements JsonEncodable {
  private String id;
  private String firstName = "";
  private String lastName = "";
  private String email = "";
  private String phone = "";
  private String city;
  private String street;
  private String country;

  public Customer() {}

  public String id() {
    return id;
  }

  public Customer id(String v) {
    id = v;
    return this;
  }

  public String firstName() {
    return firstName;
  }

  public Customer firstName(String v) {
    firstName = v == null ? "" : v;
    return this;
  }

  public String lastName() {
    return lastName;
  }

  public Customer lastName(String v) {
    lastName = v == null ? "" : v;
    return this;
  }

  public String email() {
    return email;
  }

  public Customer email(String v) {
    email = v == null ? "" : v;
    return this;
  }

  public String phone() {
    return phone;
  }

  public Customer phone(String v) {
    phone = v == null ? "" : v;
    return this;
  }

  public String city() {
    return city;
  }

  public Customer city(String v) {
    city = v;
    return this;
  }

  public String street() {
    return street;
  }

  public Customer street(String v) {
    street = v;
    return this;
  }

  public String country() {
    return country;
  }

  public Customer country(String v) {
    country = v;
    return this;
  }

  /** First and last name, trimmed. */
  public String fullName() {
    return (firstName + " " + lastName).trim();
  }

  public String firstNameOrNa() {
    return firstName.trim().isEmpty() ? "NA" : firstName;
  }

  public String lastNameOrNa() {
    return lastName.trim().isEmpty() ? "NA" : lastName;
  }

  /** A copy. */
  public Customer copy() {
    return new Customer()
        .id(id)
        .firstName(firstName)
        .lastName(lastName)
        .email(email)
        .phone(phone)
        .city(city)
        .street(street)
        .country(country);
  }

  @Override
  public Json toJson() {
    return Json.obj(
        "id", id,
        "first_name", firstName,
        "last_name", lastName,
        "email", email,
        "phone", phone,
        "city", city,
        "street", street,
        "country", country);
  }

  /** Parse the JSON form. */
  public static Customer parse(Json value) {
    Json.Obj c = value instanceof Json.Obj o ? o : Json.obj();
    return new Customer()
        .id(c.string("id"))
        .firstName(c.string("first_name", ""))
        .lastName(c.string("last_name", ""))
        .email(c.string("email", ""))
        .phone(c.string("phone", ""))
        .city(c.string("city"))
        .street(c.string("street"))
        .country(c.string("country"));
  }
}

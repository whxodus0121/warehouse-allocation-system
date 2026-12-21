package com.warehouse.customer;

import java.util.Optional;

import org.springframework.stereotype.Service;

@Service
public class CustomerService {

    private final CustomerAddressRepository addresses;

    public CustomerService(CustomerAddressRepository addresses) {
        this.addresses = addresses;
    }

    public Optional<AddressSnapshot> findOwnedAddress(long customerId, long addressId) {
        return addresses.findById(addressId).filter(address -> address.getCustomerId() == customerId)
                .map(address -> new AddressSnapshot(address.getRecipientName(), address.getPhoneNumber(),
                        address.getAddress(), address.getDetailAddress(), address.getPostalCode(), address.getRegionCode()));
    }

    public record AddressSnapshot(String recipientName, String phoneNumber, String address,
                                  String detailAddress, String postalCode, String regionCode) {
    }
}
